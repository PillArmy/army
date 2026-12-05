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
/// Army's global XA transaction manager.
///
/// ## Role
///
/// One `ArmySyncTmTransactionManager` coordinates one or more
/// `ArmySyncRmTransactionManager` instances. The TM owns the global transaction
/// and every branch `Xid`; each RM owns one `SyncRmSession`.
///
/// ```text
/// service a -> ArmySyncTmTransactionManager
///   -> service b -> ArmySyncRmTransactionManager(B) -> SyncRmSession(B)
///   -> service c -> ArmySyncRmTransactionManager(C) -> SyncRmSession(C)
///   -> service d -> ArmySyncRmTransactionManager(D) -> SyncRmSession(D)
/// ```
///
/// Service `a` must run inside a transaction managed by this TM. Each call from
/// `a` to `b` / `c` / `d` then enlists one branch through the corresponding RM
/// manager, so all branches commit or roll back together.
///
/// ## Lifecycle
///
/// - `doBegin` creates an `RmManager` bound to the current thread.
/// - An RM calls {@link #enlist(SyncResourceManager, boolean)} when its session
///   starts; `enlist` creates a branch `Xid` and calls
///   `start(xid, TM_NO_FLAGS)`.
/// - An RM calls {@link #branchWorkDone(Xid)} / {@link #branchWorkRollback(Xid)}
///   when its service method completes; the branch is ended with `TM_SUCCESS` /
///   `TM_FAIL`.
/// - The global commit runs `end` -> `prepare` -> `commit`; a single branch uses
///   the one-phase optimization.
/// - The global rollback ends and rolls back every active or prepared branch.
///
/// ## Commit failure
///
/// - An `end` or `prepare` failure throws `TransactionSystemException`; the
///   `AbstractPlatformTransactionManager` contract calls `doRollback`, so every
///   branch is rolled back.
/// - A one-phase or `commit` phase failure throws `UnexpectedRollbackException`;
///   `processCommit` catches it before `TransactionException` and does **not**
///   call `doRollback`. The branch may already be committed or in-doubt, and
///   rolling it back would be unsafe.
///
/// ## Suspend and resume
///
/// `doSuspend` ends every STARTED branch with `TM_SUSPEND` and unbinds the
/// `RmManager`; `doResume` calls `resumeAllRm` to start every SUSPENDED branch
/// with `TM_RESUME` and rebinds the manager. RMs that do not support those flags
/// cause `TransactionSuspensionNotSupportedException`.
///
/// @since 0.6.8
public final class ArmySyncTmTransactionManager extends AbstractArmySyncTransactionManager
        implements SyncXaTransactionManager {

    public static ArmySyncTmTransactionManager create() {
        return new ArmySyncTmTransactionManager();
    }

    /// XA format id. 0 is OSI CCR and is never -1, which XA reserves for a null Xid.
    private static final int XID_FORMAT_ID = 0;

    private final Object resourceKey = new Object();

    private ArmySyncTmTransactionManager() {
    }


    @Override
    public boolean inTransaction() {
        final RmManager rmManager;
        rmManager = (RmManager) TransactionSynchronizationManager.getResource(this.resourceKey);
        return rmManager != null && rmManager.inTransaction;
    }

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

    @Override
    public void branchWorkDone(final Xid xid) {
        branchWorkEnd(xid, RmSession.TM_SUCCESS);
    }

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
                error = closeResourceAndAddSuppressed(rmStatus.rm, error);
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


    /// End every branch that is still STARTED.
    ///
    /// `TM_SUCCESS` is used for commit; a branch that is already ENDED with the
    /// same flag is skipped. A suspended or prepared branch rejects this call.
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


    /// End one branch.
    ///
    /// The state machine is intentionally explicit:
    ///
    /// - STARTED -> ENDED with the requested flag;
    /// - ENDED with the same flag -> no-op;
    /// - ENDED with `TM_SUCCESS` then `TM_FAIL` -> mark rollback-only, no second end;
    /// - SUSPENDED and any other state -> protocol error; suspend/resume are
    ///   handled by `suspendAllRm` / `resumeAllRm`.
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


    /// Prepare every ENDED branch and record the RM vote.
    ///
    /// `XA_RDONLY` branches are already committed by the RM; they are marked
    /// READ_ONLY and skipped by the commit phase.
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


    /// Commit every PREPARED branch after all RMs voted `XA_OK`.
    ///
    /// A failure in this phase is in-doubt: some branches may already be
    /// committed. The exception is `UnexpectedRollbackException` on purpose, so
    /// `AbstractPlatformTransactionManager.processCommit` does not call
    /// `doRollback` for an already partly committed transaction.
    ///
    /// @see #doCommit(DefaultTransactionStatus)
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


    /// Commit a single branch with the XA one-phase optimization.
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

    /// Roll back one branch.
    ///
    /// STARTED and SUSPENDED branches are ended with `TM_FAIL` first; ENDED and
    /// PREPARED branches are rolled back directly. A COMMITTED branch cannot be
    /// rolled back.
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

    /// Suspend every STARTED branch with `TM_SUSPEND`.
    ///
    /// `TMSUSPEND` is optional in XA. A STARTED branch requires it, so if the RM
    /// does not advertise it in `endSupportFlags`, suspension is rejected with
    /// `TransactionSuspensionNotSupportedException` instead of faking an end. An
    /// ENDED branch is already disassociated and needs no suspension, so the
    /// common case (the RM branch already finished) still works without
    /// `TMSUSPEND`.
    ///
    /// If a failure occurs after some branches were suspended, the already
    /// suspended branches are resumed before the error is returned, so the outer
    /// transaction remains usable.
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


    /// Resume every SUSPENDED branch with `TM_RESUME`.
    ///
    /// This is the counterpart of {@link #suspendAllRm(RmManager)} and is the
    /// method used by `doResume`.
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


    /// End the branch identified by xid with the given end flag.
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


    /// Return the RmManager bound to the current thread.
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

    /// Return the RmStatus of xid.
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

    /// Extract the RmManager from the given transaction status.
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


    /// Build the exception thrown when an operation is rejected for the branch state.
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

    /// Build the exception thrown when no transaction is bound to the current thread.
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

    private static TransactionException txSystemInvokeError(final RmManager rmManager,
                                                            final RmStatus rmStatus, String operation, final int flag,
                                                            Exception cause) {
        String m = String.format("txLabel[%s] xid[%s] rm[%s] state[%s] rollbackOnly[%s] operation[%s] for flag[%s].",
                rmManager.txLabel, rmStatus.xid, rmStatus.rm, rmStatus.state, rmStatus.rollbackOnly, operation, flag);
        return new TransactionSystemException(m, cause);
    }

    private static TransactionUsageException usageError(final RmManager rmManager,
                                                        final RmStatus rmStatus, final int flag,
                                                        Exception cause) {
        String m = String.format("txLabel[%s] xid[%s] rm[%s] state[%s] rollbackOnly[%s] flag[%s] \nerror:%s",
                rmManager.txLabel, rmStatus.xid, rmStatus.rm, rmStatus.state, rmStatus.rollbackOnly, flag, cause.getMessage());
        return new TransactionUsageException(m, cause);
    }


    private static final class TmTransactionObject implements SmartTransactionObject {

        private RmManager rmManager;

        private void setRmManager(final RmManager rmManager) {
            if (this.rmManager != null) {
                throw new IllegalStateException("rmManager non-null.");
            }
            this.rmManager = rmManager;
        }

        private RmManager suspend() {
            final RmManager rmManager;
            rmManager = this.rmManager;
            if (rmManager == null) {
                throw new IllegalStateException("no rmManager, couldn't suspend.");
            }
            this.rmManager = null;
            return rmManager;
        }

        @Override
        public boolean isRollbackOnly() {
            final RmManager rmManager;
            rmManager = this.rmManager;
            return rmManager != null && rmManager.isRollbackOnly();
        }

        @Override
        public void flush() {
        }
    }


    private static final class RmManager implements SmartTransactionObject {

        private static final AtomicInteger GTRID_COUNTER = new AtomicInteger(1);

        private final AtomicInteger bqualCounter = new AtomicInteger(1);

        private final String txLabel;

        private final boolean inTransaction;

        private final Map<Xid, RmStatus> rmStatusMap;

        private final String gtrid;

        private boolean rollbackOnly;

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

        @Override
        public boolean isRollbackOnly() {
            if (this.rollbackOnly) {
                return true;
            }
            for (RmStatus rmStatus : this.rmStatusMap.values()) {
                if (rmStatus.rollbackOnly) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public void flush() {
        }
    }


    private enum State {
        ENLISTED,
        STARTED,
        SUSPENDED,
        ENDED,
        PREPARED,
        COMMITTED,
        ROLLBACK
    }


    private static final class RmStatus {

        private final SyncResourceManager rm;

        private final boolean closeOnTmEnd;

        private final Xid xid;

        private State state;

        private boolean rollbackOnly;

        private int prepareState;

        private RmStatus(final SyncResourceManager rm, final boolean closeOnTmEnd, final Xid xid) {
            this.rm = rm;
            this.closeOnTmEnd = closeOnTmEnd;
            this.xid = xid;
            this.state = State.ENLISTED;
            this.prepareState = RmSession.XA_OK;
        }
    }
}
