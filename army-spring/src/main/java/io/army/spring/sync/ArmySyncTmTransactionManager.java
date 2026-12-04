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

import io.army.option.Option;
import io.army.session.RmSession;
import io.army.session.SessionException;
import io.army.session.SyncResourceManager;
import io.army.session.SyncResourceManagerSpec;
import io.army.session.SyncTransactionManager;
import io.army.transaction.TransactionSystemException;
import io.army.transaction.Xid;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionSuspensionNotSupportedException;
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
        implements SyncTransactionManager {

    public static ArmySyncTmTransactionManager create() {
        return new ArmySyncTmTransactionManager();
    }

    /// XA format id. 0 is OSI CCR and is never -1, which XA reserves for a null Xid.
    private static final int XID_FORMAT_ID = 0;

    private final Object resourceKey = new Object();

    private ArmySyncTmTransactionManager() {
    }


    /// Create a Xid for a single-branch transaction.
    ///
    /// @return a one-branch Xid
    /// @see #newXid(boolean)
    public Xid newOneBranchXid() {
        return newXid(true);
    }

    /// Create a new XA `Xid`.
    ///
    /// `gtrid` is a random UUID, so every global transaction gets a unique id even
    /// across JVMs. The values fit the XA limits: `gtrid` is 36 bytes and `bqual`
    /// is at most 64 bytes. `formatId` is a fixed non-negative value and is never
    /// `-1`, which XA reserves for a null Xid.
    ///
    /// @param oneBranch `true` if the global transaction has exactly one branch:
    ///                   the returned Xid is the branch Xid and uses the fixed
    ///                   `bqual` `"0"`. `false` if the global transaction may have
    ///                   multiple branches: the returned Xid is the first branch
    ///                   Xid and uses a unique `bqual`; its `gtrid` is the global
    ///                   transaction id, and the other branch Xids must reuse that
    ///                   `gtrid` with their own unique branch qualifiers.
    /// @return a new Xid
    /// @since 0.6.8
    public Xid newXid(final boolean oneBranch) {
        final String gtrid;
        gtrid = UUID.randomUUID().toString();

        final String bqual;
        if (oneBranch) {
            bqual = "0";
        } else {
            bqual = UUID.randomUUID().toString();
        }

        return Xid.from(gtrid, bqual, XID_FORMAT_ID);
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
            throw new IllegalTransactionStateException(
                    String.format("xid[%s] is already enlisted.", xid));
        }

        try {
            rm.start(xid, RmSession.TM_NO_FLAGS);
            rmStatus.state = State.STARTED;
        } catch (Throwable e) {
            rmManager.rmStatusMap.remove(xid);
            throw new TransactionSystemException(errorMessage(rmManager, "enlist"), e);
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

        try {
            Throwable error;
            error = endAllRmIfNedd(rmManager, rmStatuses, RmSession.TM_SUCCESS);

            if (error == null) {
                if (rmCount == 1) {
                    error = commitRm(rmManager, rmStatuses.iterator().next(), RmSession.TM_ONE_PHASE);
                } else {
                    error = prepareAllRm(rmManager, rmStatuses);
                }
            }

            if (error == null && rmCount > 1) {
                commitAllRm(rmManager, rmStatuses);
            }

            if (error != null) {
                throw error;
            }
        } catch (TransactionException e) {
            // ensure rollback
            String m = String.format("txLabel[%s] commit failed.", rmManager.txLabel);
            throw new RuntimeException(m, e);
        } catch (Exception e) {
            String m = String.format("txLabel[%s] commit failed.", rmManager.txLabel);
            throw new RuntimeException(m, e);
        } catch (Throwable e) {
            throw (Error) e;
        }


    }

    @Override
    protected void doRollback(final DefaultTransactionStatus status) {
        final RmManager rmManager;
        rmManager = obtainRmManagerFromTxStatus(status);

        final Collection<RmStatus> rmStatuses;
        rmStatuses = rmManager.rmStatusMap.values();

        try {
            Throwable mainError = null;
            final Throwable endError, rollbackError;
            endError = endAllRmIfNedd(rmManager, rmStatuses, RmSession.TM_FAIL);
            rollbackError = rollbackAllRm(rmManager, rmStatuses);

            if (endError != null) {
                mainError = endError;
            } else if (rollbackError != null) {
                mainError = rollbackError;
            }
            if (mainError != null && rollbackError != null && rollbackError != mainError) {
                mainError.addSuppressed(rollbackError);
            }

            if (mainError != null) {
                throw mainError;
            }
        } catch (Exception e) {
            String m = String.format("txLabel[%s] rollback failed.", rmManager.txLabel);
            throw new RuntimeException(m, e);
        } catch (Throwable e) {
            throw (Error) e;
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

        final Throwable error;
        error = suspendAllRm(rmManager);
        if (error != null) {
            throw suspensionException(rmManager, "suspend", error);
        }

        TransactionSynchronizationManager.unbindResource(this.resourceKey);
        return txObject.suspend();
    }

    @Override
    protected void doResume(final @Nullable Object transaction, final Object suspendedResources) {
        final RmManager rmManager;
        rmManager = (RmManager) suspendedResources;

        final Throwable error;
        error = resumeAllRm(rmManager);
        if (error != null) {
            throw suspensionException(rmManager, "resume", error);
        }

        if (TransactionSynchronizationManager.hasResource(this.resourceKey)) {
            TransactionSynchronizationManager.unbindResource(this.resourceKey);
        }
        if (transaction != null) {
            ((TmTransactionObject) transaction).setRmManager(rmManager);
        }
        TransactionSynchronizationManager.bindResource(this.resourceKey, rmManager);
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

        for (RmStatus rmStatus : rmManager.rmStatusMap.values()) {
            if (!rmStatus.closeOnTmEnd) {
                continue;
            }
            try {
                rmStatus.rm.close();
            } catch (Throwable e) {
                logger.warn("Close XA resource manager failed, xid[" + rmStatus.xid + "].", e);
            }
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
    private Throwable endAllRmIfNedd(final RmManager rmManager, final Collection<RmStatus> rmStatuses,
                                     final int flag) {

        Throwable mainError = null, error;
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
    /// @see #endAllRmIfNedd(RmManager, Collection, int)
    @Nullable
    private Throwable endRmIfNeed(final RmManager rmManager, final RmStatus rmStatus, final int flag) {
        if (flag != RmSession.TM_SUCCESS
                && flag != RmSession.TM_FAIL
                && flag != RmSession.TM_SUSPEND) {
            return rejectOperationWithFlag(rmManager, rmStatus, "end", flag);
        }


        Throwable error = null;

        switch (rmStatus.state) {
            case STARTED: {
                final SyncResourceManager rm = rmStatus.rm;
                final boolean supportSuspend, actuallyEnd;
                supportSuspend = rm instanceof SyncResourceManagerSpec rms
                        && (rms.endSupportFlags() & RmSession.TM_SUSPEND) != 0;

                actuallyEnd = flag != RmSession.TM_SUSPEND || supportSuspend;

                if (actuallyEnd) {
                    try {
                        rmStatus.rm.end(rmStatus.xid, flag, Option.EMPTY_FUNC);
                    } catch (RuntimeException e) {
                        error = e;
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
                    error = rejectOperationWithFlag(rmManager, rmStatus, "end", flag);
                }
            }
            break;
            case SUSPENDED: {
                if (flag != RmSession.TM_SUSPEND) {
                    error = rejectOperationWithFlag(rmManager, rmStatus, "end", flag);
                }
            }
            break;
            default: {
                if (flag != RmSession.TM_FAIL) {
                    error = rejectOperationWithFlag(rmManager, rmStatus, "end", flag);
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
    private Throwable prepareAllRm(final RmManager rmManager, final Collection<RmStatus> rmStatuses) {
        Throwable error = null;
        try {
            for (RmStatus rmStatus : rmStatuses) {
                if (rmStatus.state != State.ENDED || rmStatus.rollbackOnly) {
                    throw rejectOperation(rmManager, rmStatus, "prepare");
                }
                rmStatus.rm.prepare(rmStatus.xid, Option.EMPTY_FUNC);
                rmStatus.state = State.PREPARED;
            } // loop
        } catch (RuntimeException e) {
            error = e;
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
    private void commitAllRm(final RmManager rmManager, final Collection<RmStatus> rmStatuses) throws Throwable {
        Throwable error;
        for (RmStatus rmStatus : rmStatuses) {

            error = commitRm(rmManager, rmStatus, RmSession.TM_NO_FLAGS);

            if (error != null) {
                throw error;
            }

        } // loop

    }


    /// Commit a single branch with the XA one-phase optimization.
    ///
    /// @see #doCommit(DefaultTransactionStatus)
    @Nullable
    private Throwable commitRm(final RmManager rmManager, final RmStatus rmStatus, final int flag) {
        Throwable error = null;
        if (flag == RmSession.TM_ONE_PHASE) {
            if (rmStatus.state != State.ENDED || rmStatus.rollbackOnly) {
                error = rejectOperationWithFlag(rmManager, rmStatus, "commit", flag);
            }
        } else if (flag != RmSession.TM_NO_FLAGS || rmStatus.state != State.PREPARED) {
            error = rejectOperationWithFlag(rmManager, rmStatus, "commit", flag);
        }

        if (error == null) {
            try {
                rmStatus.rm.commit(rmStatus.xid, flag, Option.EMPTY_FUNC);
                rmStatus.state = State.COMMITTED;
            } catch (RuntimeException e) {
                error = e;
            }
        }
        return error;

    }

    /// Roll back every branch according to its current state.
    @Nullable
    private Throwable rollbackAllRm(final RmManager rmManager, final Collection<RmStatus> rmStatuses) {
        Throwable mainError = null, error;
        for (RmStatus rmStatus : rmStatuses) {
            error = rollbackRm(rmManager, rmStatus);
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

    /// Roll back one branch.
    ///
    /// STARTED and SUSPENDED branches are ended with `TM_FAIL` first; ENDED and
    /// PREPARED branches are rolled back directly. A COMMITTED branch cannot be
    /// rolled back.
    @Nullable
    private Throwable rollbackRm(final RmManager rmManager, final RmStatus rmStatus) {
        Throwable error = null;
        switch (rmStatus.state) {
            case ENLISTED:
                // The branch was never started; there is nothing to roll back.
                rmStatus.state = State.ROLLBACK;
                break;
            case ENDED: {
                try {
                    rmStatus.rm.rollback(rmStatus.xid, Option.EMPTY_FUNC);
                    rmStatus.state = State.ROLLBACK;
                } catch (RuntimeException e) {
                    error = e;
                }
            }
            break;
            case PREPARED: {
                if (rmStatus.prepareState != RmSession.XA_RDONLY) {
                    try {
                        rmStatus.rm.rollback(rmStatus.xid, Option.EMPTY_FUNC);
                        rmStatus.state = State.ROLLBACK;
                    } catch (RuntimeException e) {
                        error = e;
                    }
                }
            }
            break;
            case ROLLBACK:
                break;
            default:
                error = rejectOperation(rmManager, rmStatus, "rollback");

        } // switch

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
    @Nullable
    private Throwable suspendAllRm(final RmManager rmManager) {
        Throwable mainError = null;
        for (RmStatus rmStatus : rmManager.rmStatusMap.values()) {
            switch (rmStatus.state) {
                case STARTED: {
                    try {
                        if (!supportsEndFlag(rmStatus.rm, RmSession.TM_SUSPEND)) {
                            throw new TransactionSuspensionNotSupportedException(
                                    String.format("rm[%s] doesn't support TM_SUSPEND, xid[%s].",
                                            rmStatus.rm, rmStatus.xid));
                        }
                        rmStatus.rm.end(rmStatus.xid, RmSession.TM_SUSPEND, Option.EMPTY_FUNC);
                        rmStatus.state = State.SUSPENDED;
                        rmStatus.endFlag = RmSession.TM_SUSPEND;
                    } catch (Throwable e) {
                        if (mainError == null) {
                            mainError = e;
                        } else {
                            mainError.addSuppressed(e);
                        }
                    }
                }
                break;
                case ENDED:
                case SUSPENDED:
                case ENLISTED: {
                    // Already ended, already suspended, or never started.
                }
                break;
                case PREPARED:
                case COMMITTED:
                case ROLLBACK: {
                    final IllegalTransactionStateException error;
                    error = new IllegalTransactionStateException(
                            String.format("xid[%s] cannot be suspended, state[%s].",
                                    rmStatus.xid, rmStatus.state));
                    if (mainError == null) {
                        mainError = error;
                    } else {
                        mainError.addSuppressed(error);
                    }
                }
                break;
            }
        }

        if (mainError != null) {
            final Throwable resumeError;
            resumeError = resumeAllRm(rmManager);
            if (resumeError != null) {
                mainError.addSuppressed(resumeError);
            }
        }
        return mainError;
    }

    /// Resume every SUSPENDED branch with `TM_RESUME`.
    ///
    /// This is the counterpart of {@link #suspendAllRm(RmManager)} and is the
    /// method used by `doResume`.
    @Nullable
    private Throwable resumeAllRm(final RmManager rmManager) {
        Throwable mainError = null;
        for (RmStatus rmStatus : rmManager.rmStatusMap.values()) {
            switch (rmStatus.state) {
                case SUSPENDED: {
                    try {
                        if (!supportsStartFlag(rmStatus.rm, RmSession.TM_RESUME)) {
                            throw new TransactionSuspensionNotSupportedException(
                                    String.format("rm[%s] doesn't support TM_RESUME, xid[%s].",
                                            rmStatus.rm, rmStatus.xid));
                        }
                        rmStatus.rm.start(rmStatus.xid, RmSession.TM_RESUME);
                        rmStatus.state = State.STARTED;
                        rmStatus.endFlag = RmSession.TM_NO_FLAGS;
                    } catch (Throwable e) {
                        if (mainError == null) {
                            mainError = e;
                        } else {
                            mainError.addSuppressed(e);
                        }
                    }
                }
                break;
                case STARTED:
                case ENDED:
                case ENLISTED: {
                    // Already active, already ended, or never started.
                }
                break;
                case PREPARED:
                case COMMITTED:
                case ROLLBACK: {
                    final IllegalTransactionStateException error;
                    error = new IllegalTransactionStateException(
                            String.format("xid[%s] cannot be resumed, state[%s].",
                                    rmStatus.xid, rmStatus.state));
                    if (mainError == null) {
                        mainError = error;
                    } else {
                        mainError.addSuppressed(error);
                    }
                }
                break;
            }
        }
        return mainError;
    }

    private void branchWorkEnd(final Xid xid, final int flag) {
        final RmManager rmManager;
        rmManager = obtainCurrentRmManager();

        final RmStatus rmStatus;
        rmStatus = obtainRmStatus(xid, rmManager);

        try {
            endRmIfNeed(rmManager, rmStatus, flag);
        } catch (IllegalTransactionStateException e) {
            throw e;
        } catch (Throwable e) {
            throw new TransactionSystemException(errorMessage(rmManager, "end"), e);
        }
    }


    private RmManager obtainCurrentRmManager() {
        final RmManager rmManager;
        rmManager = (RmManager) TransactionSynchronizationManager.getResource(this.resourceKey);
        if (rmManager == null || !rmManager.inTransaction) {
            throw notInTransaction(rmManager);
        }
        return rmManager;
    }

    private RmStatus obtainRmStatus(final Xid xid, final RmManager rmManager) {
        final RmStatus rmStatus;
        rmStatus = rmManager.rmStatusMap.get(xid);
        if (rmStatus == null) {
            throw new IllegalTransactionStateException(
                    String.format("xid[%s] is not enlisted.", xid));
        }
        return rmStatus;
    }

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

    private static boolean supportsEndFlag(final SyncResourceManager rm, final int flag) {
        return rm instanceof SyncResourceManagerSpec spec
                && (spec.endSupportFlags() & flag) != 0;
    }

    private static boolean supportsStartFlag(final SyncResourceManager rm, final int flag) {
        return rm instanceof SyncResourceManagerSpec spec
                && (spec.startSupportFlags() & flag) != 0;
    }

    private static boolean supportsCommitFlag(final SyncResourceManager rm, final int flag) {
        return rm instanceof SyncResourceManagerSpec spec
                && (spec.commitSupportFlags() & flag) != 0;
    }

    private static String errorMessage(final RmManager rmManager, final String operation) {
        return String.format("xa transaction[%s] %s all rm failed.", rmManager.txLabel, operation);
    }

    private static IllegalTransactionStateException rejectOperationWithFlag(final RmManager rmManager,
                                                                            final RmStatus rmStatus, String methodName, final int flag) {
        String m = String.format("txLabel[%s] xid[%s] rm[%s] state[%s] rollbackOnly[%s] reject %s(%s).",
                rmManager.txLabel, rmStatus.xid, rmStatus.rm, rmStatus.state, rmStatus.rollbackOnly, methodName, flag);
        return new IllegalTransactionStateException(m);
    }

    private static IllegalTransactionStateException rejectOperation(final RmManager rmManager,
                                                                    final RmStatus rmStatus, String methodName) {
        String m = String.format("txLabel[%s] xid[%s] rm[%s] state[%s] rollbackOnly[%s] reject %s().",
                rmManager.txLabel, rmStatus.xid, rmStatus.rm, rmStatus.state, rmStatus.rollbackOnly, methodName);
        return new IllegalTransactionStateException(m);
    }

    private static IllegalTransactionStateException notInTransaction(final @Nullable RmManager rmManager) {
        final String label;
        if (rmManager == null) {
            label = "";
        } else {
            label = rmManager.txLabel == null ? "" : rmManager.txLabel;
        }
        return new IllegalTransactionStateException(
                String.format("current context[%s] is not an existing xa transaction.", label));
    }

    private static RuntimeException suspensionException(final RmManager rmManager, final String operation,
                                                        final Throwable error) {
        if (error instanceof TransactionException e) {
            return e;
        }
        if (error instanceof SessionException e) {
            return SpringUtils.wrapSessionError(e);
        }
        return new TransactionSystemException(
                String.format("xa transaction[%s] %s failed.", rmManager.txLabel, operation), error);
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

        private int endFlag;

        private boolean rollbackOnly;

        private int prepareState;

        private RmStatus(final SyncResourceManager rm, final boolean closeOnTmEnd, final Xid xid) {
            this.rm = rm;
            this.closeOnTmEnd = closeOnTmEnd;
            this.xid = xid;
            this.state = State.ENLISTED;
            this.endFlag = RmSession.TM_NO_FLAGS;
            this.prepareState = RmSession.XA_OK;
        }
    }
}
