/*
 * Copyright 2023-present the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.army.spring.sync;

import io.army.executor.RmException;
import io.army.option.Option;
import io.army.session.RmSession;
import io.army.session.RmSpec;
import io.army.session.SyncResourceManager;
import io.army.spring.SpringUtils;
import io.army.transaction.Xid;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.*;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/// # ArmySyncTmTransactionManager
///
/// Army's global XA (DTP) transaction manager.
///
/// ## Role
///
/// One instance owns the global transaction and every branch `Xid`. It coordinates
/// one or more `ArmySyncRmTransactionManager` instances; each RM manager owns one
/// `SyncRmSession`, and that session is one branch of the global transaction.
///
/// ```text
/// service a -> ArmySyncTmTransactionManager
///   -> service b -> ArmySyncRmTransactionManager(B) -> SyncRmSession(B)
///   -> service c -> ArmySyncRmTransactionManager(C) -> SyncRmSession(C)
/// ```
///
/// Service `a` must run inside a transaction managed by this TM. Every call from
/// `a` to `b` / `c` then enlists one branch through the corresponding RM manager,
/// so all branches commit or roll back together.
///
/// ## Thread binding
///
/// The `RmManager` of the current transaction is bound to the current thread under
/// `resourceKey`. `inTransaction`, `enlist` and `branchWorkEnd` read that binding;
/// the template methods receive the same object through `TmTransactionObject`.
///
/// ## Branch lifecycle
///
/// - `doBegin` binds a new transactional `RmManager`.
/// - An RM calls {@link #enlist(SyncResourceManager, boolean)}; `enlist` allocates
///   a branch `Xid` and calls `start(xid, TM_NO_FLAGS)`.
/// - An RM calls {@link #branchWorkDone(Xid)} / {@link #branchWorkRollback(Xid)}
///   when its service method completes; the branch is ended with `TM_SUCCESS` /
///   `TM_FAIL`.
/// - `doCommit` ends every branch, then commits:
///     - one branch: `commit(xid, TM_ONE_PHASE)`;
///     - multiple branches: `prepare` every branch, then commit every prepared
///       branch.
/// - `doRollback` ends every branch with `TM_FAIL` and rolls back every branch.
///
/// ## Commit failure
///
/// - An `end` or `prepare` failure is returned to `doCommit`; `doCommit` rolls
///   back all branches and rethrows. The error is
///   `IllegalTransactionStateException` for a rejected branch state, or
///   `TransactionSystemException` for a failed RM invocation.
/// - A one-phase or two-phase `commit` failure is **not** rolled back, because the
///   branch may already be committed or in-doubt. `commitAllRm` reports it as
///   `HeuristicCompletionException`.
///
/// ## Suspend and resume
///
/// `doSuspend` ends every `STARTED` branch with `TM_SUSPEND` and unbinds the
/// `RmManager`; `doResume` starts every `SUSPENDED` branch with `TM_RESUME` and
/// rebinds it. When a branch does not advertise the optional XA suspend/resume
/// flag, `suspendAllRm` / `resumeAllRm` only change the branch state; this class
/// never throws `TransactionSuspensionNotSupportedException`.
///
/// @since 0.6.8
public final class ArmySyncTmTransactionManager extends AbstractArmySyncTransactionManager
        implements SyncXaTransactionManager {


    public static ArmySyncTmTransactionManager create() {
        return new ArmySyncTmTransactionManager();
    }

    /// XA format id used for every branch `Xid`.
    ///
    /// `0` is the OSI CCR format id; `-1` is reserved by XA for a null `Xid`, so it
    /// is never used here.
    ///
    /// @see #enlist(SyncResourceManager, boolean)
    private static final int XID_FORMAT_ID = 0;

    /// Thread-bound key of the current `RmManager`.
    ///
    /// @see #inTransaction()
    /// @see #enlist(SyncResourceManager, boolean)
    private final Object resourceKey = new Object();

    /// Create the manager. Use {@link #create()} instead.
    ///
    /// @see #create()
    private ArmySyncTmTransactionManager() {
    }


    /// Return whether the current thread is bound to a global transaction owned by
    /// this manager.
    ///
    /// A `RmManager` bound for `PROPAGATION_SUPPORTS` without an outer transaction
    /// has `inTransaction == false`, so this method answers `false` even though a
    /// binding exists.
    ///
    /// @see ArmySyncRmTransactionManager#doBegin(Object, TransactionDefinition)
    /// @see ArmySyncRmTransactionManager#doCommit(DefaultTransactionStatus)
    /// @see ArmySyncRmTransactionManager#doRollback(DefaultTransactionStatus)
    @Override
    public boolean inTransaction() {
        final RmManager rmManager;
        rmManager = (RmManager) TransactionSynchronizationManager.getResource(this.resourceKey);
        return rmManager != null && rmManager.inTransaction;
    }

    /// Enlist one RM session as a new branch of the current global transaction.
    ///
    /// A branch `Xid` is built from the global `gtrid`, the branch qualifier
    /// counter and `XID_FORMAT_ID`, then `rm.start(xid, TM_NO_FLAGS)` is called.
    /// `closeOnTmEnd` records whether `doCleanupAfterCompletion` must close the RM.
    ///
    /// A duplicate `Xid`, a failed `start` or an `Error` marks the global
    /// transaction rollback-only and rethrows; a `start` failure is wrapped in
    /// `TransactionSystemException`.
    ///
    /// @see ArmySyncRmTransactionManager#doBegin(Object, TransactionDefinition)
    @Override
    public void enlist(final SyncResourceManager rm, final boolean closeOnTmEnd) {
        final RmManager rmManager;
        rmManager = obtainCurrentRmManager();

        final int bqual;
        bqual = rmManager.bqualCounter.getAndAdd(1);

        final Xid xid;
        xid = Xid.from(rmManager.gtrid, Integer.toString(bqual), XID_FORMAT_ID);

        final RmStatus rmStatus;
        rmStatus = new RmStatus(rm, closeOnTmEnd, xid);

        if (rmManager.rmStatusMap.putIfAbsent(xid, rmStatus) != null) {
            rmManager.rollbackOnly = true;
            String m = String.format("txLabel[%s] rm[%s] xid[%s] is already enlisted.", rmManager.txLabel, rm, xid);
            throw new IllegalTransactionStateException(m);
        }

        try {
            rm.start(xid, RmSession.TM_NO_FLAGS);
            rmStatus.state = State.STARTED;
        } catch (Exception e) {
            rmManager.rollbackOnly = true;
            throw txSystemInvokeError(rmManager, rmStatus, "start", RmSession.TM_NO_FLAGS, e);
        } catch (Error e) {
            rmManager.rollbackOnly = true;
            throw e;
        }
    }

    /// End one branch as a successful work unit.
    ///
    /// @see ArmySyncRmTransactionManager#doCommit(DefaultTransactionStatus)
    /// @see #branchWorkEnd(Xid, int)
    @Override
    public void branchWorkDone(final Xid xid) {
        branchWorkEnd(xid, RmSession.TM_SUCCESS);
    }

    /// End one branch as a failed work unit.
    ///
    /// The branch is marked rollback-only, so the global transaction cannot commit
    /// it even when every other branch succeeds.
    ///
    /// @see ArmySyncRmTransactionManager#doRollback(DefaultTransactionStatus)
    /// @see #branchWorkEnd(Xid, int)
    @Override
    public void branchWorkRollback(final Xid xid) {
        branchWorkEnd(xid, RmSession.TM_FAIL);
    }


    @Override
    protected Object doGetTransaction(final TransactionDefinition definition) {
        final TmTransactionObject txObject;
        txObject = new TmTransactionObject();

        final RmManager rmManager;
        rmManager = (RmManager) TransactionSynchronizationManager.getResource(this.resourceKey);
        if (rmManager != null) {
            txObject.setRmManager(rmManager);
        }
        return txObject;
    }

    @Override
    protected boolean isExistingTransaction(final Object transaction) {
        final RmManager rmManager;
        rmManager = ((TmTransactionObject) transaction).rmManager;
        return rmManager != null && rmManager.inTransaction;
    }

    @Override
    protected boolean isNeedSuspend(final Object transaction) {
        return ((TmTransactionObject) transaction).rmManager != null;
    }

    @Override
    protected void doGetSessionForPropagationSupport(final Object transaction,
                                                     final TransactionDefinition definition) {
        final TmTransactionObject txObject;
        txObject = (TmTransactionObject) transaction;
        if (txObject.rmManager != null) {
            throw new IllegalTransactionStateException("rmManager non-null.");
        }

        final RmManager rmManager;
        rmManager = new RmManager(definition.getName(), false);
        TransactionSynchronizationManager.bindResource(this.resourceKey, rmManager);
        txObject.setRmManager(rmManager);
    }

    @Override
    protected void doBegin(final Object transaction, final TransactionDefinition definition) {
        final TmTransactionObject txObject;
        txObject = (TmTransactionObject) transaction;
        if (txObject.rmManager != null) {
            throw new IllegalTransactionStateException(
                    "Army XA doesn't support nested transaction with savepoint.");
        }

        final RmManager rmManager;
        rmManager = new RmManager(definition.getName(), true);
        TransactionSynchronizationManager.bindResource(this.resourceKey, rmManager);
        txObject.setRmManager(rmManager);
    }

    @Override
    protected void doCommit(final DefaultTransactionStatus status) {
        final RmManager rmManager;
        rmManager = obtainRmManagerFromTxStatus(status);

        final Collection<RmStatus> rmStatuses;
        rmStatuses = rmManager.rmStatusMap.values();

        final int rmCount = rmStatuses.size();
        if (rmCount == 0) {
            return;
        }

        RuntimeException error;
        error = endAllRmIfNeed(rmManager, rmStatuses, RmSession.TM_SUCCESS);

        if (error == null) {
            if (rmCount > 1) {
                error = prepareAllRm(rmManager, rmStatuses);
            } else if ((error = commitRm(rmManager, rmStatuses.iterator().next(), RmSession.TM_ONE_PHASE)) != null) {
                // one phase commit failed, don't rollback
                throw error;
            }
        }

        if (error != null) {
            final RuntimeException rollbackError;
            rollbackError = rollbackAllRm(rmManager, rmStatuses);
            if (rollbackError != null) {
                error.addSuppressed(rollbackError);
            }
            throw error;
        }

        if (rmCount > 1) {
            commitAllRm(rmManager, rmStatuses);
        }
    }

    @Override
    protected void doRollback(final DefaultTransactionStatus status) {
        final RmManager rmManager;
        rmManager = obtainRmManagerFromTxStatus(status);

        final Collection<RmStatus> rmStatuses;
        rmStatuses = rmManager.rmStatusMap.values();

        if (rmStatuses.isEmpty()) {
            return;
        }

        final RuntimeException endError, rollbackError, mainError;
        endError = endAllRmIfNeed(rmManager, rmStatuses, RmSession.TM_FAIL);
        rollbackError = rollbackAllRm(rmManager, rmStatuses);

        if (endError != null && rollbackError != null) {
            endError.addSuppressed(rollbackError);
        }

        if (endError != null) {
            mainError = endError;
        } else {
            mainError = rollbackError;
        }

        if (mainError != null) {
            throw mainError;
        }

    }

    @Override
    protected void doSetRollbackOnly(final DefaultTransactionStatus status) {
        final RmManager rmManager;
        rmManager = obtainRmManagerFromTxStatus(status);

        rmManager.rollbackOnly = true;

    }

    @Override
    protected Object doSuspend(final Object transaction) {
        final TmTransactionObject txObject;
        txObject = (TmTransactionObject) transaction;

        final RmManager rmManager;
        rmManager = txObject.rmManager;
        if (rmManager == null) {
            throw new IllegalTransactionStateException("rmManager null.");
        }

        suspendAllRm(rmManager);

        TransactionSynchronizationManager.unbindResource(this.resourceKey);
        return txObject.suspend();
    }

    @Override
    protected void doResume(final @Nullable Object transaction, final Object suspendedResources) {
        final RmManager rmManager;
        rmManager = (RmManager) suspendedResources;

        resumeAllRm(rmManager);

        if (TransactionSynchronizationManager.hasResource(this.resourceKey)) {
            TransactionSynchronizationManager.unbindResource(this.resourceKey);
        }

        TransactionSynchronizationManager.bindResource(this.resourceKey, rmManager);

        if (transaction != null) {
            ((TmTransactionObject) transaction).setRmManager(rmManager);
        }
    }

    @Override
    protected void doCleanupAfterCompletion(final Object transaction) {
        if (TransactionSynchronizationManager.hasResource(this.resourceKey)) {
            TransactionSynchronizationManager.unbindResource(this.resourceKey);
        }

        final TmTransactionObject txObject;
        txObject = (TmTransactionObject) transaction;
        final RmManager rmManager;
        rmManager = txObject.rmManager;
        txObject.rmManager = null;
        if (rmManager == null) {
            return;
        }

        Throwable error = null;
        for (RmStatus rmStatus : rmManager.rmStatusMap.values()) {
            if (rmStatus.closeOnTmEnd) {
                error = SpringUtils.closeResourceInSequence(rmStatus.rm, error);
            }

        } // loop

        if (error != null) {
            if (error instanceof Error) {
                throw (Error) error;
            }
            logger.debug("txLabel[{}] could not close {} .", rmManager.txLabel, SyncXaTransactionManager.class.getName(), error);
        }

    }

    @Override
    protected boolean useSavepointForNestedTransaction() {
        return false;
    }


    /// End every branch that still needs an end call.
    ///
    /// Each branch is delegated to {@link #endRmIfNeed}. The failures are
    /// aggregated: the first failure is returned and every later failure is
    /// suppressed into it.
    ///
    /// @see #doCommit(DefaultTransactionStatus)
    /// @see #doRollback(DefaultTransactionStatus)
    @Nullable
    private RuntimeException endAllRmIfNeed(final RmManager rmManager, final Collection<RmStatus> rmStatuses,
                                            final int flag) {

        RuntimeException mainError = null, error;
        for (RmStatus rmStatus : rmStatuses) {

            error = endRmIfNeed(rmManager, rmStatus, flag);

            if (error == null) {
                continue;
            }

            if (mainError == null) {
                mainError = error;
            } else {
                mainError.addSuppressed(error);
            }

        } // loop

        return mainError;
    }


    /// End one branch according to its current state.
    ///
    /// - `STARTED`: call `rm.end(xid, flag)`; `TM_SUSPEND` is actually sent only
    ///   when the RM advertises `TM_SUSPEND` in `endSupportFlags`;
    /// - `ENDED`: no-op, unless a `TM_SUCCESS` end meets a rollback-only branch,
    ///   which is rejected;
    /// - `SUSPENDED`: only another `TM_SUSPEND` is accepted;
    /// - any other state: every flag except `TM_FAIL` is rejected.
    ///
    /// `TM_FAIL` also marks the branch rollback-only. A rejection is an
    /// `IllegalTransactionStateException`; a failed RM call is a
    /// `TransactionSystemException`.
    ///
    /// @see #endAllRmIfNeed(RmManager, Collection, int)
    /// @see #branchWorkEnd(Xid, int)
    @Nullable
    private RuntimeException endRmIfNeed(final RmManager rmManager, final RmStatus rmStatus, final int flag) {
        if (flag != RmSession.TM_SUCCESS
                && flag != RmSession.TM_FAIL
                && flag != RmSession.TM_SUSPEND) {
            return rejectOperation(rmManager, rmStatus, "end", flag);
        }


        RuntimeException error = null;

        switch (rmStatus.state) {
            case STARTED: {
                final SyncResourceManager rm = rmStatus.rm;
                final boolean supportSuspend, actuallyEnd;
                supportSuspend = (rm.endSupportFlags() & RmSession.TM_SUSPEND) != 0;

                actuallyEnd = flag != RmSession.TM_SUSPEND || supportSuspend;

                if (actuallyEnd) {
                    try {
                        rmStatus.rm.end(rmStatus.xid, flag, Option.EMPTY_FUNC);
                    } catch (RuntimeException e) {
                        error = txSystemInvokeError(rmManager, rmStatus, "end", flag, e);
                        break;
                    }
                }

                if (flag == RmSession.TM_SUSPEND) {
                    rmStatus.state = State.SUSPENDED;
                } else {
                    rmStatus.state = State.ENDED;
                }

                if (flag == RmSession.TM_FAIL) {
                    rmStatus.rollbackOnly = true;
                }
            }
            break;
            case ENDED: {
                if (flag == RmSession.TM_SUCCESS && rmStatus.rollbackOnly) {
                    error = rejectOperation(rmManager, rmStatus, "end", flag);
                }
            }
            break;
            case SUSPENDED: {
                if (flag != RmSession.TM_SUSPEND) {
                    error = rejectOperation(rmManager, rmStatus, "end", flag);
                }
            }
            break;
            default: {
                if (flag != RmSession.TM_FAIL) {
                    error = rejectOperation(rmManager, rmStatus, "end", flag);
                }
            }
        } // switch

        return error;
    }


    /// Prepare every branch and record each RM vote.
    ///
    /// A globally rollback-only manager, a branch that is not `ENDED`, or a
    /// rollback-only branch is rejected before `prepare` is called. An `XA_RDONLY`
    /// vote is stored in `prepareState` so that `commitRm` skips the commit call.
    ///
    /// A rejected state is returned as `IllegalTransactionStateException`; a failed
    /// RM call is returned as `TransactionSystemException`.
    ///
    /// @see #doCommit(DefaultTransactionStatus)
    @Nullable
    private RuntimeException prepareAllRm(final RmManager rmManager, final Collection<RmStatus> rmStatuses) {

        RuntimeException error = null;
        RmStatus currentRmStatus = null;
        try {
            final boolean globalRollbackOnly = rmManager.rollbackOnly;
            for (RmStatus rmStatus : rmStatuses) {
                currentRmStatus = rmStatus;

                if (globalRollbackOnly || rmStatus.state != State.ENDED || rmStatus.rollbackOnly) {
                    error = rejectOperation(rmManager, rmStatus, "prepare", RmSession.TM_NO_FLAGS);
                    break;
                }
                rmStatus.prepareState = rmStatus.rm.prepare(rmStatus.xid, Option.EMPTY_FUNC);
                rmStatus.state = State.PREPARED;
            } // loop
        } catch (RuntimeException e) {
            if (currentRmStatus == null) {
                error = e;
            } else {
                error = txSystemInvokeError(rmManager, currentRmStatus, "prepare", RmSession.TM_NO_FLAGS, e);
            }
        }
        return error;
    }


    /// Commit every prepared branch after all RMs voted `XA_OK`.
    ///
    /// A failure is reported as `HeuristicCompletionException`:
    ///
    /// - a heuristically rolled-back branch is `STATE_ROLLED_BACK` when no branch
    ///   has committed yet, otherwise `STATE_MIXED`;
    /// - a non-heuristic failure is `STATE_UNKNOWN`;
    /// - any other heuristic outcome is rethrown as is.
    ///
    /// This phase never rolls back: some branches may already be committed, so the
    /// caller only propagates the error.
    ///
    /// @see #doCommit(DefaultTransactionStatus)
    /// @see #commitRm(RmManager, RmStatus, int)
    private void commitAllRm(final RmManager rmManager, final Collection<RmStatus> rmStatuses) {
        RuntimeException error;
        int successCount = 0;
        for (RmStatus rmStatus : rmStatuses) {

            error = commitRm(rmManager, rmStatus, RmSession.TM_NO_FLAGS);

            if (error == null) {
                successCount++;
                continue;
            }

            if (error instanceof HeuristicCompletionException e) {
                if (e.getOutcomeState() == HeuristicCompletionException.STATE_ROLLED_BACK) {
                    if (successCount == 0) {
                        throw error;
                    } else {
                        throw new HeuristicCompletionException(HeuristicCompletionException.STATE_MIXED, error);
                    }
                }
                throw error;
            }

            throw new HeuristicCompletionException(HeuristicCompletionException.STATE_UNKNOWN, error);

        } // loop


    }


    /// Commit one branch.
    ///
    /// `TM_ONE_PHASE` requires an `ENDED`, not rollback-only branch; `TM_NO_FLAGS`
    /// requires a `PREPARED` branch. An `XA_RDONLY` prepared branch is marked
    /// committed without an RM call. `XA_HEURCOM`, `XA_HEURRB` and `XA_HEURMIX`
    /// are translated to the matching `HeuristicCompletionException` outcome; every
    /// other failure becomes `TransactionSystemException`.
    ///
    /// @see #doCommit(DefaultTransactionStatus)
    /// @see #commitAllRm(RmManager, Collection)
    @Nullable
    private RuntimeException commitRm(final RmManager rmManager, final RmStatus rmStatus, final int flag) {
        RuntimeException error = null;
        if (flag == RmSession.TM_ONE_PHASE) {
            if (rmManager.rollbackOnly || rmStatus.state != State.ENDED || rmStatus.rollbackOnly) {
                error = rejectOperation(rmManager, rmStatus, "commit", flag);
            }
        } else if (flag != RmSession.TM_NO_FLAGS || rmStatus.state != State.PREPARED) {
            error = rejectOperation(rmManager, rmStatus, "commit", flag);
        }

        if (error != null) {
            return error;
        }

        if (flag == RmSession.TM_NO_FLAGS && rmStatus.prepareState == RmSession.XA_RDONLY) {
            rmStatus.state = State.COMMITTED;
            return null;
        }

        try {
            rmStatus.rm.commit(rmStatus.xid, flag, Option.EMPTY_FUNC);
            rmStatus.state = State.COMMITTED;
        } catch (HeuristicCompletionException e) {
            error = e;
        } catch (RmException e) {
            error = switch (e.getXaCode()) {
                case RmException.XA_HEURCOM ->
                        new HeuristicCompletionException(HeuristicCompletionException.STATE_COMMITTED, e);
                case RmException.XA_HEURRB ->
                        new HeuristicCompletionException(HeuristicCompletionException.STATE_ROLLED_BACK, e);
                case RmException.XA_HEURMIX ->
                        new HeuristicCompletionException(HeuristicCompletionException.STATE_MIXED, e);
                default -> txSystemInvokeError(rmManager, rmStatus, "commit", flag, e);
            };
        } catch (RuntimeException e) {
            error = txSystemInvokeError(rmManager, rmStatus, "commit", flag, e);
        }
        return error;

    }

    /// Roll back every branch according to its current state.
    ///
    /// Failures are aggregated. A heuristically committed branch turns the result
    /// into `STATE_MIXED` when at least one earlier branch rolled back; a
    /// non-heuristic failure becomes `STATE_UNKNOWN`.
    ///
    /// @see #doCommit(DefaultTransactionStatus)
    /// @see #doRollback(DefaultTransactionStatus)
    @Nullable
    private RuntimeException rollbackAllRm(final RmManager rmManager, final Collection<RmStatus> rmStatuses) {
        RuntimeException mainError = null, error;
        int successCount = 0;
        boolean noMixed = true;
        for (RmStatus rmStatus : rmStatuses) {
            error = rollbackRm(rmManager, rmStatus);
            if (error == null) {
                successCount++;
                continue;
            }

            if (error instanceof HeuristicCompletionException e) {
                if (noMixed && successCount > 0
                        && e.getOutcomeState() == HeuristicCompletionException.STATE_COMMITTED) {
                    error = new HeuristicCompletionException(HeuristicCompletionException.STATE_MIXED, error);
                    noMixed = false;
                }
            } else if (mainError == null) {
                error = new HeuristicCompletionException(HeuristicCompletionException.STATE_UNKNOWN, error);
            }

            if (mainError == null) {
                mainError = error;
            } else {
                mainError.addSuppressed(error);
            }


        } // loop
        return mainError;
    }

    /// Roll back one branch according to its current state.
    ///
    /// `ENLISTED` was never started, so only the state changes to `ROLLBACK`.
    /// `STARTED`, `SUSPENDED`, `ENDED` and non-read-only `PREPARED` branches are
    /// rolled back through {@link #invokeRollback}. `ROLLBACK` is a no-op. A
    /// `COMMITTED` branch cannot be rolled back and is reported as `STATE_MIXED`.
    ///
    /// @see #rollbackAllRm(RmManager, Collection)
    @Nullable
    private RuntimeException rollbackRm(final RmManager rmManager, final RmStatus rmStatus) {

        RuntimeException error = null;
        switch (rmStatus.state) {
            case ENLISTED:
                // The branch was never started; there is nothing to roll back.
                rmStatus.state = State.ROLLBACK;
                break;
            case STARTED:
            case SUSPENDED:
            case ENDED: {
                error = invokeRollback(rmManager, rmStatus);
            }
            break;
            case PREPARED: {
                if (rmStatus.prepareState != RmSession.XA_RDONLY) {
                    error = invokeRollback(rmManager, rmStatus);
                }
            }
            break;
            case ROLLBACK:
                break;
            case COMMITTED: {
                Exception e = rejectOperation(rmManager, rmStatus, "rollback", RmSpec.TM_NO_FLAGS);
                error = new HeuristicCompletionException(HeuristicCompletionException.STATE_MIXED, e);
            }
            break;
            default:
                error = rejectOperation(rmManager, rmStatus, "rollback", RmSpec.TM_NO_FLAGS);

        } // switch

        return error;
    }

    /// Invoke `rm.rollback(xid)` and translate the result.
    ///
    /// A `HeuristicCompletionException` is returned as is; `RmException` heuristic
    /// codes are translated to the matching outcome; every other failure becomes
    /// `TransactionSystemException`.
    ///
    /// @see #rollbackRm(RmManager, RmStatus)
    @Nullable
    private RuntimeException invokeRollback(RmManager rmManager, RmStatus rmStatus) {
        RuntimeException error = null;
        try {
            rmStatus.rm.rollback(rmStatus.xid, Option.EMPTY_FUNC);
            rmStatus.state = State.ROLLBACK;
        } catch (HeuristicCompletionException e) {
            error = e;
        } catch (RmException e) {
            error = switch (e.getXaCode()) {
                case RmException.XA_HEURCOM ->
                        new HeuristicCompletionException(HeuristicCompletionException.STATE_COMMITTED, e);
                case RmException.XA_HEURRB ->
                        new HeuristicCompletionException(HeuristicCompletionException.STATE_ROLLED_BACK, e);
                case RmException.XA_HEURMIX ->
                        new HeuristicCompletionException(HeuristicCompletionException.STATE_MIXED, e);
                default -> txSystemInvokeError(rmManager, rmStatus, "rollback", RmSpec.TM_NO_FLAGS, e);
            };
        } catch (RuntimeException e) {
            error = txSystemInvokeError(rmManager, rmStatus, "rollback", RmSpec.TM_NO_FLAGS, e);
        }
        return error;
    }

    /// End one branch with `TM_SUSPEND`.
    ///
    /// @see #suspendAllRm(RmManager)
    @Nullable
    private RuntimeException suspendRm(final RmManager rmManager, final RmStatus rmStatus) {
        RuntimeException error = null;
        try {
            rmStatus.rm.end(rmStatus.xid, RmSession.TM_SUSPEND, Option.EMPTY_FUNC);
        } catch (RuntimeException e) {
            error = txSystemInvokeError(rmManager, rmStatus, "suspend", RmSpec.TM_SUSPEND, e);
        }
        return error;
    }

    /// Start one branch with `TM_RESUME`.
    ///
    /// @see #resumeAllRm(RmManager)
    @Nullable
    private RuntimeException resumeRm(final RmManager rmManager, final RmStatus rmStatus) {
        RuntimeException error = null;
        try {
            rmStatus.rm.start(rmStatus.xid, RmSession.TM_RESUME);
        } catch (RuntimeException e) {
            error = txSystemInvokeError(rmManager, rmStatus, "resume", RmSpec.TM_SUSPEND, e);
        }
        return error;
    }

    /// Suspend every started branch.
    ///
    /// A `STARTED` branch is sent `end(xid, TM_SUSPEND)` only when the RM
    /// advertises `TM_SUSPEND` in `endSupportFlags`; without that support only the
    /// branch state changes to `SUSPENDED` (logical suspend), matching XA's
    /// optional `TMSUSPEND`. `ENLISTED`, `ENDED` and `SUSPENDED` branches are
    /// no-ops; any other state is rejected.
    ///
    /// An RM failure is accumulated and thrown after the loop, so a sibling branch
    /// may already be suspended.
    ///
    /// @see #doSuspend(Object)
    private void suspendAllRm(final RmManager rmManager) {
        RuntimeException mainError = null, error;
        for (RmStatus rmStatus : rmManager.rmStatusMap.values()) {

            error = null;

            switch (rmStatus.state) {
                case STARTED: {
                    if ((rmStatus.rm.endSupportFlags() & RmSession.TM_SUSPEND) != 0) {
                        error = suspendRm(rmManager, rmStatus);
                    }

                    if (error == null) {
                        rmStatus.state = State.SUSPENDED;
                    }
                }
                break;
                case ENLISTED:
                case ENDED:
                case SUSPENDED:
                    // no-op
                    break;
                default:
                    error = rejectOperation(rmManager, rmStatus, "suspend", RmSpec.TM_NO_FLAGS);

            } // switch

            if (error == null) {
                continue;
            }

            if (mainError == null) {
                mainError = error;
            } else {
                mainError.addSuppressed(error);
            }

        } // loop

        if (mainError != null) {
            throw mainError;
        }
    }


    /// Resume every suspended branch.
    ///
    /// A `SUSPENDED` branch is sent `start(xid, TM_RESUME)` only when the RM
    /// advertises `TM_RESUME` in `startSupportFlags`; without that support only the
    /// branch state changes back to `STARTED` (logical resume). `ENLISTED`,
    /// `STARTED` and `ENDED` branches are no-ops; any other state is rejected.
    ///
    /// An RM failure is accumulated and thrown after the loop.
    ///
    /// @see #doResume(Object, Object)
    private void resumeAllRm(final RmManager rmManager) {
        RuntimeException mainError = null, error;
        for (RmStatus rmStatus : rmManager.rmStatusMap.values()) {

            error = null;

            switch (rmStatus.state) {
                case SUSPENDED: {
                    if ((rmStatus.rm.startSupportFlags() & RmSession.TM_RESUME) != 0) {
                        error = resumeRm(rmManager, rmStatus);
                    }

                    if (error == null) {
                        rmStatus.state = State.STARTED;
                    }
                }
                break;
                case ENLISTED:
                case STARTED:
                case ENDED:
                    // no-op
                    break;
                default:
                    error = rejectOperation(rmManager, rmStatus, "resume", RmSpec.TM_NO_FLAGS);
            } // switch

            if (error == null) {
                continue;
            }

            if (mainError == null) {
                mainError = error;
            } else {
                mainError.addSuppressed(error);
            }

        } // loop

        if (mainError != null) {
            throw mainError;
        }

    }


    /// End the branch identified by `xid` on behalf of an RM manager.
    ///
    /// A failure marks the global transaction rollback-only and is rethrown: a
    /// `TransactionException` as is, anything else wrapped in
    /// `TransactionUsageException`.
    ///
    /// @see #branchWorkDone(Xid)
    /// @see #branchWorkRollback(Xid)
    private void branchWorkEnd(final Xid xid, final int flag) {
        final RmManager rmManager;
        rmManager = obtainCurrentRmManager();

        final RmStatus rmStatus;
        rmStatus = obtainRmStatus(xid, rmManager);

        final Exception error;
        error = endRmIfNeed(rmManager, rmStatus, flag);

        if (error != null) {
            rmManager.rollbackOnly = true;
            if (error instanceof TransactionException e) {
                throw e;
            } else {
                throw usageError(rmManager, rmStatus, flag, error);
            }

        }
    }


    /// Return the transactional `RmManager` bound to the current thread.
    ///
    /// A missing or non-transactional binding is rejected.
    ///
    /// @see #enlist(SyncResourceManager, boolean)
    /// @see #branchWorkEnd(Xid, int)
    private RmManager obtainCurrentRmManager() {
        final RmManager rmManager;
        rmManager = (RmManager) TransactionSynchronizationManager.getResource(this.resourceKey);
        if (rmManager == null || !rmManager.inTransaction) {
            throw notInTransaction(rmManager);
        }
        return rmManager;
    }

    /// Return the branch status registered for `xid`.
    ///
    /// @see #branchWorkEnd(Xid, int)
    private RmStatus obtainRmStatus(final Xid xid, final RmManager rmManager) {
        final RmStatus rmStatus;
        rmStatus = rmManager.rmStatusMap.get(xid);
        if (rmStatus == null) {
            throw new IllegalTransactionStateException(
                    String.format("xid[%s] is not enlisted.", xid));
        }
        return rmStatus;
    }

    /// Extract the `RmManager` from the given transaction status.
    ///
    /// A missing manager is rejected.
    ///
    /// @see #doCommit(DefaultTransactionStatus)
    /// @see #doRollback(DefaultTransactionStatus)
    /// @see #doSetRollbackOnly(DefaultTransactionStatus)
    private static RmManager obtainRmManagerFromTxStatus(final DefaultTransactionStatus status) {
        final TmTransactionObject txObject;
        txObject = (TmTransactionObject) status.getTransaction();
        final RmManager rmManager;
        rmManager = txObject.rmManager;
        if (rmManager == null) {
            throw new IllegalTransactionStateException(
                    String.format("xa transaction[%s] has no RmManager.", status.getTransactionName()));
        }
        return rmManager;
    }


    /// Build the `IllegalTransactionStateException` for a rejected branch
    /// operation.
    ///
    /// @see #endRmIfNeed(RmManager, RmStatus, int)
    /// @see #commitRm(RmManager, RmStatus, int)
    private static IllegalTransactionStateException rejectOperation(final RmManager rmManager,
                                                                    final RmStatus rmStatus, String methodName, final int flag) {
        String m = String.format("txLabel[%s] xid[%s] rm[%s] state[%s] branch rollbackOnly[%s] global rollbackOnly[%s] reject %s(%s).",
                rmManager.txLabel, rmStatus.xid, rmStatus.rm, rmStatus.state,
                rmStatus.rollbackOnly, rmManager.rollbackOnly, methodName, flag);
        return new IllegalTransactionStateException(m);
    }

    /// Build the `IllegalTransactionStateException` for a missing thread binding.
    ///
    /// @see #obtainCurrentRmManager()
    private static IllegalTransactionStateException notInTransaction(final @Nullable RmManager rmManager) {
        final String label;
        if (rmManager == null) {
            label = "";
        } else {
            label = rmManager.txLabel == null ? "" : rmManager.txLabel;
        }
        String m = String.format("current context[%s] is not an existing xa transaction.", label);
        return new IllegalTransactionStateException(m);
    }

    /// Build the `TransactionSystemException` for a failed RM invocation.
    ///
    /// @see #enlist(SyncResourceManager, boolean)
    /// @see #endRmIfNeed(RmManager, RmStatus, int)
    /// @see #prepareAllRm(RmManager, Collection)
    private static TransactionException txSystemInvokeError(final RmManager rmManager,
                                                            final RmStatus rmStatus, String operation, final int flag,
                                                            Exception cause) {
        String m = String.format("txLabel[%s] xid[%s] rm[%s] state[%s] rollbackOnly[%s] operation[%s] for flag[%s].",
                rmManager.txLabel, rmStatus.xid, rmStatus.rm, rmStatus.state, rmStatus.rollbackOnly, operation, flag);
        return new TransactionSystemException(m, cause);
    }

    /// Build the `TransactionUsageException` for a failed branch work end.
    ///
    /// @see #branchWorkEnd(Xid, int)
    private static TransactionUsageException usageError(final RmManager rmManager,
                                                        final RmStatus rmStatus, final int flag,
                                                        Exception cause) {
        String m = String.format("txLabel[%s] xid[%s] rm[%s] state[%s] rollbackOnly[%s] flag[%s] \nerror:%s",
                rmManager.txLabel, rmStatus.xid, rmStatus.rm, rmStatus.state, rmStatus.rollbackOnly, flag, cause.getMessage());
        return new TransactionUsageException(m, cause);
    }


    /// Transaction object handed to Spring, carrying the current `RmManager`.
    ///
    /// @see #doGetTransaction(TransactionDefinition)
    private static final class TmTransactionObject implements SmartTransactionObject {

        private RmManager rmManager;

        /// Attach the current `RmManager`.
        ///
        /// @see #doGetTransaction(TransactionDefinition)
        /// @see #doBegin(Object, TransactionDefinition)
        /// @see #doGetSessionForPropagationSupport(Object, TransactionDefinition)
        private void setRmManager(final RmManager rmManager) {
            if (this.rmManager != null) {
                throw new IllegalStateException("rmManager non-null.");
            }
            this.rmManager = rmManager;
        }

        /// Detach and return the current `RmManager`.
        ///
        /// @see #doSuspend(Object)
        private RmManager suspend() {
            final RmManager rmManager;
            rmManager = this.rmManager;
            if (rmManager == null) {
                throw new IllegalStateException("no rmManager, couldn't suspend.");
            }
            this.rmManager = null;
            return rmManager;
        }

        /// Delegate the rollback-only check to the current `RmManager`.
        ///
        /// @see RmManager#isRollbackOnly()
        @Override
        public boolean isRollbackOnly() {
            final RmManager rmManager;
            rmManager = this.rmManager;
            return rmManager != null && rmManager.isRollbackOnly();
        }

        /// No-op: Army sessions flush through their own lifecycle.
        ///
        /// @see SmartTransactionObject#flush()
        @Override
        public void flush() {
        }
    }


    /// Per-thread state of one global transaction.
    ///
    /// It holds the branch map, the global `gtrid` and the global rollback-only
    /// flag. A `SUPPORTS` manager is created with `inTransaction == false` and an
    /// empty branch map.
    ///
    /// @see #doBegin(Object, TransactionDefinition)
    private static final class RmManager implements SmartTransactionObject {

        private static final AtomicInteger GTRID_COUNTER = new AtomicInteger(1);

        private final AtomicInteger bqualCounter = new AtomicInteger(1);

        private final String txLabel;

        private final boolean inTransaction;

        private final Map<Xid, RmStatus> rmStatusMap;

        private final String gtrid;

        private boolean rollbackOnly;

        /// Create the state of one global transaction scope.
        ///
        /// @see #doBegin(Object, TransactionDefinition)
        /// @see #doGetSessionForPropagationSupport(Object, TransactionDefinition)
        private RmManager(final @Nullable String txLabel, final boolean inTransaction) {
            this.txLabel = txLabel;
            this.inTransaction = inTransaction;
            if (inTransaction) {
                this.rmStatusMap = new HashMap<>();
                this.gtrid = UUID.randomUUID().toString().replace("-", "")
                        + GTRID_COUNTER.getAndAdd(1);
            } else {
                this.rmStatusMap = Map.of();
                this.gtrid = "";
            }
        }

        /// Return whether the global transaction or any branch is rollback-only.
        ///
        /// @see TmTransactionObject#isRollbackOnly()
        @Override
        public boolean isRollbackOnly() {
            if (this.rollbackOnly) {
                return true;
            }
            boolean rollbackOnlyValue = false;
            for (RmStatus rmStatus : this.rmStatusMap.values()) {
                if (rmStatus.rollbackOnly) {
                    rollbackOnlyValue = true;
                    break;
                }
            }
            return rollbackOnlyValue;
        }

        /// No-op: Army sessions flush through their own lifecycle.
        ///
        /// @see SmartTransactionObject#flush()
        @Override
        public void flush() {
        }
    }


    /// State machine of one branch.
    ///
    /// @see RmStatus
    private enum State {
        ENLISTED,
        STARTED,
        SUSPENDED,
        ENDED,
        PREPARED,
        COMMITTED,
        ROLLBACK
    }


    /// State of one enlisted branch.
    ///
    /// @see #enlist(SyncResourceManager, boolean)
    private static final class RmStatus {

        private final SyncResourceManager rm;

        private final boolean closeOnTmEnd;

        private final Xid xid;

        private State state;

        private boolean rollbackOnly;

        private int prepareState;

        /// Create a branch status; a new branch starts `ENLISTED` with `XA_OK`.
        ///
        /// @see #enlist(SyncResourceManager, boolean)
        private RmStatus(final SyncResourceManager rm, final boolean closeOnTmEnd, final Xid xid) {
            this.rm = rm;
            this.closeOnTmEnd = closeOnTmEnd;
            this.xid = xid;
            this.state = State.ENLISTED;
            this.prepareState = RmSession.XA_OK;
        }
    }
}
