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

import io.army.session.SyncResourceManager;
import io.army.session.SyncTransactionManager;
import io.army.transaction.Xid;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.Map;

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

    private final Object resourceKey = new Object();

    private ArmySyncTmTransactionManager() {
    }

    @Override
    public Xid newOneBranchXid() {
        return null;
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
        rmManager = (RmManager) TransactionSynchronizationManager.getResource(this.resourceKey);
        if (rmManager == null || !rmManager.inTransaction) {
            String m = String.format("current context[%s] is not existing xa transaction.", safeTxLabel(rmManager));
            throw new IllegalTransactionStateException(m);
        }

        rmManager.enlist(rm, closeOnTmEnd);

    }

    @Override
    public void branchWorkDone(Xid xid) throws IllegalTransactionStateException {

    }

    @Override
    public void branchWorkRollback(Xid xid) throws IllegalTransactionStateException {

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
    protected void doGetSessionForPropagationSupport(final Object transaction,
                                                     final TransactionDefinition definition)
            throws TransactionException {
        final TmTransactionObject txObject = (TmTransactionObject) transaction;
        if (txObject.rmManager != null) {
            throw new IllegalTransactionStateException("rmManager non-null.");
        }

        txObject.setRmManager(new RmManager(definition.getName(), false));

    }


    @Override
    protected boolean isNeedSuspend(final Object transaction) throws TransactionException {
        return ((TmTransactionObject) transaction).rmManager != null;
    }

    @Override
    protected void doBegin(final Object transaction, final TransactionDefinition definition)
            throws TransactionException {
        final TmTransactionObject txObject = (TmTransactionObject) transaction;
        if (txObject.rmManager != null) {
            throw new IllegalTransactionStateException("army xa don't support nested transactions with savepoint.");
        }
        txObject.setRmManager(new RmManager(definition.getName(), true));
    }

    @Override
    protected void doCommit(final DefaultTransactionStatus status) throws TransactionException {
        throw notImplemented("doCommit");
    }

    @Override
    protected void doRollback(final DefaultTransactionStatus status) throws TransactionException {
        throw notImplemented("doRollback");
    }


    @Override
    protected void doSetRollbackOnly(DefaultTransactionStatus status) throws TransactionException {
        super.doSetRollbackOnly(status);
    }

    @Override
    protected Object doSuspend(Object transaction) throws TransactionException {
        return super.doSuspend(transaction);
    }

    @Override
    protected void doResume(@Nullable Object transaction, Object suspendedResources) throws TransactionException {
        super.doResume(transaction, suspendedResources);
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
        super.doCleanupAfterCompletion(transaction);
    }

    @Override
    protected boolean useSavepointForNestedTransaction() {
        return false;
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

    private static UnsupportedOperationException notImplemented(final String method) {
        final String message;
        message = String.format("%s is not implemented yet.", method);
        return new UnsupportedOperationException(message);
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

    private static final class RmManager {

        private final String txLabel;

        private final boolean inTransaction;

        private final Map<Xid, RmStatus> rmStatusMap;

        private RmManager(@Nullable String txLabel, boolean inTransaction) {
            this.txLabel = txLabel;
            this.inTransaction = inTransaction;
            if (inTransaction) {
                this.rmStatusMap = new HashMap<>();
            } else {
                this.rmStatusMap = Map.of();
            }
        }

        void enlist(SyncResourceManager rm, boolean closeOnTmEnd) throws IllegalTransactionStateException {

        }

    } // RmManager

    private static final class RmStatus {

        private final SyncResourceManager rm;

        private RmStatus(SyncResourceManager rm) {
            this.rm = rm;
        }


    }


}
