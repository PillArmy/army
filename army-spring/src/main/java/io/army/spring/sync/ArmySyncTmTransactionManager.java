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
import io.army.session.*;
import io.army.transaction.TransactionSystemException;
import io.army.transaction.Xid;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/// # ArmySyncXaTransactionManager
///
/// Skeleton of Army's global XA transaction manager.
///
/// The manager is intended to own the global `Xid` and coordinate one or more
/// per-RM managers. The template methods currently throw
/// `UnsupportedOperationException`; they are the extension points for the 2PC
/// flow (`start` / `end` / `prepare` / `commit` / `rollback`).
///
/// ## Intended responsibility
///
/// - create the global `Xid` when a global transaction begins;
/// - keep the global context available to per-RM managers;
/// - coordinate `end`, `prepare`, `commit` and `rollback` across the enlisted
///   RM branches;
/// - handle suspend/resume and cleanup.
///
/// The per-RM managers are created with
/// `ArmySyncRmTransactionManager.create(ArmySyncXaTransactionManager, SyncSessionFactory)`.
///
/// @since 0.6.8
public final class ArmySyncTmTransactionManager extends AbstractArmySyncTransactionManager implements SyncTransactionManager {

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
    public void enlist(SyncResourceManager rm, boolean closeOnTmEnd) throws IllegalTransactionStateException {
        final RmManager rmManager;
        rmManager = obtainCurrentRmManager();

        final Xid xid = Xid.from(rmManager.gtrid, Integer.toString(rmManager.bqualCounter.getAndAdd(1)), XID_FORMAT_ID);
        final RmStatus rmStatus = new RmStatus(rm, closeOnTmEnd, xid);

        if (rmManager.rmStatusMap.putIfAbsent(xid, rmStatus) != null) {
            if (closeOnTmEnd) {
                closeResource(rm, null);
            }
            throw new IllegalStateException("rmStatusMap already contains xid " + xid);
        }

        try {
            rm.start(xid, RmSession.TM_NO_FLAGS);
            rmStatus.state = State.STARTED;
        } catch (Throwable e) {
            throw new TransactionSystemException(errorMessage(rm, rmManager, "start"), e);
        }

    }

    @Override
    public void branchWorkDone(Xid xid) throws IllegalTransactionStateException {
        branchWorkEnd(xid, RmSession.TM_SUCCESS);
    }


    @Override
    public void branchWorkRollback(Xid xid) throws IllegalTransactionStateException {
        branchWorkEnd(xid, RmSession.TM_FAIL);
    }


    @Override
    protected Object doGetTransaction(final TransactionDefinition definition) throws TransactionException {
        final TmTransactionObject txObject = new TmTransactionObject();
        final RmManager rmManager;
        rmManager = (RmManager) TransactionSynchronizationManager.getResource(this.resourceKey);
        if (rmManager != null) {
            txObject.setRmManager(rmManager);
        }
        return txObject;
    }

    @Override
    protected boolean isExistingTransaction(Object transaction) throws TransactionException {
        final RmManager rmManager = ((TmTransactionObject) transaction).rmManager;
        return rmManager != null && rmManager.inTransaction;
    }

    @Override
    protected boolean isNeedSuspend(final Object transaction) throws TransactionException {
        return ((TmTransactionObject) transaction).rmManager != null;
    }

    @Override
    protected void doGetSessionForPropagationSupport(final Object transaction,
                                                     final TransactionDefinition definition)
            throws TransactionException {
        final TmTransactionObject txObject = (TmTransactionObject) transaction;
        if (txObject.rmManager != null) {
            throw new IllegalTransactionStateException("rmManager non-null.");
        }

        final RmManager rmManager = new RmManager(definition.getName(), false);
        txObject.setRmManager(rmManager);

        TransactionSynchronizationManager.bindResource(this.resourceKey, rmManager);
    }


    @Override
    protected void doBegin(final Object transaction, final TransactionDefinition definition)
            throws TransactionException {
        final TmTransactionObject txObject = (TmTransactionObject) transaction;
        if (txObject.rmManager != null) {
            throw new IllegalTransactionStateException("army xa don't support nested transactions with savepoint.");
        }

        final RmManager rmManager = new RmManager(definition.getName(), true);
        TransactionSynchronizationManager.bindResource(this.resourceKey, rmManager);
    }

    @Override
    protected void doCommit(final DefaultTransactionStatus status) throws TransactionException {
        final RmManager rmManager;
        rmManager = obtainRmManagerFromTxStatus(status);

        final Collection<RmStatus> rmStatuses = rmManager.rmStatusMap.values();

        Throwable error;

        try {
            error = endAllRmIfNeed(rmManager, rmStatuses, RmSession.TM_SUCCESS);
        } catch (Throwable e) {
            error = e;
        }

        if (rmStatuses.size() == 1) {
            try {
                error = onePhaseCommitRm(rmManager, rmStatuses);
            } catch (Throwable e) {
                error = e;
            }
        } else {
            if (error == null) {
                try {
                    error = prepareAllRm(rmManager, rmStatuses);
                } catch (Throwable e) {
                    error = e;
                }
            }

            if (error == null) {
                try {
                    error = commitAllRm(rmManager, rmStatuses);
                } catch (Throwable e) {
                    error = e;
                }
            }
        }


        if (error != null) {
            Throwable rollbackError;
            try {
                rollbackError = rollbackAllRm(rmManager, rmStatuses);
            } catch (Throwable e) {
                rollbackError = e;
            }
            if (rollbackError != null) {
                error.addSuppressed(rollbackError);
            }
        }

        if (error != null) {
            if (error instanceof SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            } else if (error instanceof RuntimeException) {
                throw (RuntimeException) error;
            } else {
                String m = String.format("xa transaction[%s] commit all rm error", status.getTransactionName());
                throw new RuntimeException(m, error);
            }
        }

    }


    @Override
    protected void doRollback(final DefaultTransactionStatus status) throws TransactionException {

        final RmManager rmManager;
        rmManager = obtainRmManagerFromTxStatus(status);

        final Throwable error;
        error = rollbackAllRm(rmManager, rmManager.rmStatusMap.values());
        if (error != null) {
            String m = String.format("xa transaction[%s] rollback all rm error", status.getTransactionName());
            throw new TransactionSystemException(m, error);
        }

    }


    @Override
    protected void doSetRollbackOnly(DefaultTransactionStatus status) throws TransactionException {
        final RmManager rmManager;
        rmManager = obtainRmManagerFromTxStatus(status);
        rmManager.rollbackOnly = true;
        for (RmStatus rmStatus : rmManager.rmStatusMap.values()) {
            rmStatus.rollbackOnly = true;
        }
    }

    @Override
    protected Object doSuspend(Object transaction) throws TransactionException {
        final TmTransactionObject txObject;
        txObject = (TmTransactionObject) transaction;

        final RmManager rmManager;
        rmManager = txObject.rmManager;
        if (rmManager == null) {
            throw new IllegalTransactionStateException("rmManager null.");
        }

        TransactionSynchronizationManager.unbindResource(this.resourceKey);

        final Throwable error;
        ;
        error = endAllRmIfNeed(rmManager, rmManager.rmStatusMap.values(), RmSession.TM_SUSPEND);
        if (error != null) {
            if (error instanceof TransactionException e) {
                throw e;
            } else if (error instanceof SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            } else {
                String m = String.format("xa transaction[%s] suspend all rm error", rmManager.txLabel);
                throw new TransactionSystemException(m, error);
            }
        }
        return txObject.suspend();
    }

    @Override
    protected void doResume(@Nullable Object transaction, Object suspendedResources) throws TransactionException {

        if (TransactionSynchronizationManager.hasResource(this.resourceKey)) {
            // From non-transactional code running in active transaction synchronization
            // -> can be safely removed, will be closed on transaction completion.
            TransactionSynchronizationManager.unbindResource(this.resourceKey);
        }

        final RmManager rmManager;
        rmManager = (RmManager) suspendedResources;
        if (transaction != null) {
            final TmTransactionObject txObject;
            txObject = (TmTransactionObject) transaction;
            txObject.setRmManager(rmManager);
        }


        TransactionSynchronizationManager.bindResource(this.resourceKey, rmManager);

    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
        super.doCleanupAfterCompletion(transaction);
    }

    @Override
    protected boolean useSavepointForNestedTransaction() {
        return false;
    }

    @Nullable
    private Throwable endAllRmIfNeed(RmManager rmManager, Collection<RmStatus> rmStatuses, final int flag) {

        Throwable mainError = null, error;
        int successCount = 0;
        for (RmStatus rmStatus : rmStatuses) {

            if (rmStatus.state == State.ENDED) {
                if ((flag == RmSession.TM_SUCCESS && !rmStatus.rollbackOnly)
                        || (flag == RmSession.TM_FAIL && rmStatus.rollbackOnly)) {
                    successCount++;
                }
                continue;
            }

            error = catchEnd(rmManager, rmStatus, flag);
            if (error == null) {
                if (rmStatus.state == State.ENDED && !rmStatus.rollbackOnly) {
                    successCount++;
                }
                continue;
            }

            if (mainError == null) {
                mainError = error;
            } else {
                mainError.addSuppressed(error);
            }

        } // loop

        error = null;
        if (successCount != rmStatuses.size()) {
            error = rmOperationCountError(rmManager.txLabel, "end", successCount, rmStatuses.size());
        }

        if (mainError == null) {
            mainError = error;
        } else if (error != null) {
            mainError.addSuppressed(error);
        }

        return mainError;
    }


    @Nullable
    private Throwable prepareAllRm(RmManager rmManager, Collection<RmStatus> rmStatuses) {

        Throwable mainError = null, error;
        int successCount = 0;
        for (RmStatus rmStatus : rmStatuses) {
            if (rmStatus.rollbackOnly || rmStatus.state != State.ENDED) {
                // no bug , never here
                break;
            }

            error = catchRmPrepare(rmManager, rmStatus);
            if (error == null) {
                if (rmStatus.state == State.PREPARED) {
                    successCount++;
                    continue;
                }
                break;
            }

            if (mainError == null) {
                mainError = error;
            } else {
                mainError.addSuppressed(error);
            }

        } // loop

        error = null;
        if (successCount != rmStatuses.size()) {
            error = rmOperationCountError(rmManager.txLabel, "prepare", successCount, rmStatuses.size());
        }

        if (mainError == null) {
            mainError = error;
        } else if (error != null) {
            mainError.addSuppressed(error);
        }

        return mainError;
    }


    @Nullable
    private Throwable onePhaseCommitRm(RmManager rmManager, Collection<RmStatus> rmStatuses) {
        if (rmStatuses.size() != 1) {
            String m = String.format("xa transaction[%s] one phase commit only support single rm", rmManager.txLabel);
            throw new IllegalStateException(m);
        }

        Throwable mainError = null;
        try {
            for (RmStatus rmStatus : rmStatuses) {
                if (rmStatus.rollbackOnly || rmStatus.state != State.ENDED) {
                    String m = String.format("xa transaction[%s] rm phase commit only support end state", rmManager.txLabel);
                    throw new IllegalStateException(m);
                }

                rmStatus.rm.commit(rmStatus.xid, RmSession.TM_ONE_PHASE, Option.EMPTY_FUNC);
                rmStatus.state = State.COMMITTED;

            } // loop
        } catch (Throwable e) {
            mainError = e;
        }
        return mainError;
    }

    @Nullable
    private Throwable commitAllRm(RmManager rmManager, Collection<RmStatus> rmStatuses) {

        Throwable mainError = null, error;
        int successCount = 0;
        for (RmStatus rmStatus : rmStatuses) {
            if (rmStatus.rollbackOnly || rmStatus.state != State.PREPARED) {
                // no bug , never here
                break;
            }

            error = catchRmCommit(rmManager, rmStatus);
            if (error == null) {
                if (rmStatus.state == State.COMMITTED) {
                    successCount++;
                    continue;
                }
                break;
            }

            if (mainError == null) {
                mainError = error;
            } else {
                mainError.addSuppressed(error);
            }

        } // loop

        error = null;
        if (successCount != rmStatuses.size()) {
            error = rmOperationCountError(rmManager.txLabel, "commit", successCount, rmStatuses.size());
        }

        if (mainError == null) {
            mainError = error;
        } else if (error != null) {
            mainError.addSuppressed(error);
        }

        return mainError;
    }


    @Nullable
    private Throwable rollbackAllRm(RmManager rmManager, Collection<RmStatus> rmStatuses) {

        Throwable mainError = null, error;
        int successCount = 0;
        for (RmStatus rmStatus : rmStatuses) {

            error = catchRmRollback(rmManager, rmStatus);
            if (error == null) {
                if (rmStatus.state == State.ROLLBACK) {
                    successCount++;
                }
                continue;
            }

            if (mainError == null) {
                mainError = error;
            } else {
                mainError.addSuppressed(error);
            }

        } // loop

        error = null;
        if (successCount != rmStatuses.size()) {
            error = rmOperationCountError(rmManager.txLabel, "rollback", successCount, rmStatuses.size());
        }

        if (mainError == null) {
            mainError = error;
        } else if (error != null) {
            mainError.addSuppressed(error);
        }

        return mainError;
    }


    @Nullable
    private Throwable catchEnd(RmManager rmManager, RmStatus rmStatus, int flag) {
        Throwable error = null;
        try {
            doBranchWorkEnd(rmManager, rmStatus, flag);
        } catch (Throwable e) {
            error = e;
        }
        return error;
    }

    @Nullable
    private Throwable catchRmPrepare(RmManager rmManager, RmStatus rmStatus) {
        Throwable error = null;
        try {
            rmStatus.prepareState = rmStatus.rm.prepare(rmStatus.xid, Option.EMPTY_FUNC);
            rmStatus.state = State.PREPARED;
        } catch (Throwable e) {
            error = new TransactionSystemException(errorMessage(rmStatus.rm, rmManager, "prepare"), e);
        }
        return error;
    }

    @Nullable
    private Throwable catchRmCommit(RmManager rmManager, RmStatus rmStatus) {
        Throwable error = null;
        try {
            rmStatus.rm.commit(rmStatus.xid, RmSession.TM_NO_FLAGS, Option.EMPTY_FUNC);
            rmStatus.state = State.COMMITTED;
        } catch (Throwable e) {
            error = new TransactionSystemException(errorMessage(rmStatus.rm, rmManager, "commit"), e);
        }
        return error;
    }

    @Nullable
    private Throwable catchRmRollback(RmManager rmManager, RmStatus rmStatus) {
        Throwable error = null;
        try {
            rmStatus.rm.rollback(rmStatus.xid, Option.EMPTY_FUNC);
            rmStatus.state = State.ROLLBACK;
        } catch (Throwable e) {
            error = new TransactionSystemException(errorMessage(rmStatus.rm, rmManager, "rollback"), e);
        }
        return error;
    }


    private void branchWorkEnd(Xid xid, int flag) throws IllegalTransactionStateException {
        final RmManager rmManager;
        rmManager = obtainCurrentRmManager();

        final RmStatus rmStatus;
        rmStatus = obtainRmStatus(xid, rmManager);

        doBranchWorkEnd(rmManager, rmStatus, flag);
    }


    private void doBranchWorkEnd(RmManager rmManager, RmStatus rmStatus, final int flag) {
        try {
            final SyncResourceManager rm = rmStatus.rm;

            final boolean actualExecuteEnd;
            switch (flag) {
                case RmSession.TM_SUCCESS:
                case RmSession.TM_FAIL: {
                    if (rmStatus.endFlag != RmSession.TM_NO_FLAGS) {
                        throw rejectEnd(rmManager, rmStatus, flag);
                    }
                    actualExecuteEnd = true;
                }
                break;
                case RmSession.TM_SUSPEND: {
                    if (rmStatus.endFlag != RmSession.TM_NO_FLAGS) {
                        throw rejectEnd(rmManager, rmStatus, flag);
                    }

                    actualExecuteEnd = rm instanceof SyncResourceManagerSpec rms
                            && (rms.endSupportFlags() & RmSession.TM_SUSPEND) != 0;
                }
                break;
                default:
                    throw rejectEnd(rmManager, rmStatus, flag);
            }


            if (actualExecuteEnd) {
                rm.end(rmStatus.xid, flag, Option.EMPTY_FUNC);
            }
            rmStatus.state = State.ENDED;
            rmStatus.endFlag = flag;
            if (flag == RmSession.TM_FAIL) {
                rmStatus.rollbackOnly = true;
            }
        } catch (IllegalTransactionStateException e) {
            throw e;
        } catch (Throwable e) {
            throw new TransactionSystemException(errorMessage(rmStatus.rm, rmManager, "end"), e);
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

    private RmStatus obtainRmStatus(Xid xid, RmManager rmManager) {
        final RmStatus rmStatus = rmManager.rmStatusMap.get(xid);
        if (rmStatus == null) {
            String m = String.format("xid[%s] not enlisted", xid);
            throw new IllegalTransactionStateException(m);
        }
        return rmStatus;
    }

    private static RmManager obtainRmManagerFromTxStatus(DefaultTransactionStatus status) {
        final TmTransactionObject txObject;
        txObject = (TmTransactionObject) status.getTransaction();
        final RmManager rmManager = txObject.rmManager;

        if (rmManager == null) {
            String m = String.format("xa transaction[%s] no RmManager", status.getTransactionName());
            throw new IllegalTransactionStateException(m);
        }
        return rmManager;
    }

    private static String safeTxLabel(@Nullable RmManager rmManager) {
        String label;
        if (rmManager == null) {
            label = "";
        } else {
            label = rmManager.txLabel;
            if (label == null) {
                label = "";
            }
        }
        return label;
    }

    private static IllegalTransactionStateException rmOperationCountError(@Nullable String txLabel, String operation,
                                                                          int successCount, int expectCount) {
        String m = String.format("xa transaction[%s] %s all rm failed, successCount[%d] but expect[%d]",
                txLabel, operation, successCount, expectCount);
        return new IllegalTransactionStateException(m);
    }

    private static IllegalTransactionStateException notInTransaction(@Nullable RmManager rmManager) {
        String m = String.format("current context[%s] is not existing xa transaction.", safeTxLabel(rmManager));
        return new IllegalTransactionStateException(m);
    }

    private static IllegalTransactionStateException rejectEnd(RmManager rmManager, RmStatus rmStatus, int flag) {
        String m = String.format("txLabel[%s] xid[%s] rm[%s] current endFlag[%s] not match,reject end() with %s",
                rmManager.txLabel, rmStatus.xid, rmStatus.rm, rmStatus.endFlag, flag);
        return new IllegalTransactionStateException(m);
    }


    private static String errorMessage(SyncResourceManager rm, RmManager rmManager, String methodName) {
        return String.format("invoke %s method failed, tx label[%s] rm[%s].", methodName, rmManager.txLabel, rm);
    }


    private static final class TmTransactionObject {

        private RmManager rmManager;

        private void setRmManager(final RmManager rmManager) {
            if (this.rmManager != null) {
                throw new IllegalStateException("rmManager non-null.");
            }
            this.rmManager = rmManager;
        }

        private RmManager suspend() {
            final RmManager rmManager = this.rmManager;
            if (rmManager == null) {
                throw new IllegalStateException("no rmManager , couldn't suspend.");
            }
            this.rmManager = null;
            return rmManager;
        }


    } //TmTransactionObject

    private static final class RmManager implements SmartTransactionObject {

        private static final AtomicInteger GTRID_COUNTER = new AtomicInteger(1);

        private final AtomicInteger bqualCounter = new AtomicInteger(1);

        private final String txLabel;

        private final boolean inTransaction;

        private final Map<Xid, RmStatus> rmStatusMap;

        private final String gtrid;

        private boolean rollbackOnly = false;

        private RmManager(@Nullable String txLabel, boolean inTransaction) {
            this.txLabel = txLabel;
            this.inTransaction = inTransaction;
            if (inTransaction) {
                this.rmStatusMap = new HashMap<>();
                this.gtrid = UUID.randomUUID().toString().replace("-", "") + GTRID_COUNTER.getAndAdd(1);
            } else {
                this.rmStatusMap = Map.of();
                this.gtrid = "";
            }

        }

        @Override
        public boolean isRollbackOnly() {
            boolean isRollbackOnly = false;
            for (RmStatus rmStatus : rmStatusMap.values()) {
                if (rmStatus.rollbackOnly) {
                    isRollbackOnly = true;
                    break;
                }
            }
            return isRollbackOnly;
        }


    } // RmManager


    private enum State {
        ENLISTED,
        STARTED,
        ENDED,
        PREPARED,
        COMMITTED,
        ROLLBACK
    }

    private static final class RmStatus {

        private final SyncResourceManager rm;

        private final boolean closeOnTmEnd;

        private final Xid xid;

        private State state = State.ENLISTED;

        private int endFlag = RmSession.TM_NO_FLAGS;

        private boolean rollbackOnly = false;

        private int prepareState = RmSession.XA_OK;

        private RmStatus(SyncResourceManager rm, boolean closeOnTmEnd, Xid xid) {
            this.rm = rm;
            this.closeOnTmEnd = closeOnTmEnd;
            this.xid = xid;
        }


    } // RmStatus


}
