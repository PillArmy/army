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
import io.army.transaction.TransactionInfo;
import io.army.transaction.TransactionOption;
import io.army.transaction.Xid;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.*;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

import java.util.function.Supplier;

/// # ArmySyncRmTransactionManager
///
/// Skeleton of Army's per-RM XA transaction manager.
///
/// It is created with a global `ArmySyncXaTransactionManager` and a
/// `SyncSessionFactory`. The manager is intended to:
///
/// - obtain the global `Xid` from the XA manager;
/// - create and bind a `SyncRmSession` for its own session factory;
/// - start the RM branch with a branch `Xid`;
/// - leave `commit` / `rollback` to the global XA manager when it participates
///   in a global transaction.
///
/// The template methods currently throw `UnsupportedOperationException`.
///
/// @since 0.6.8
public final class ArmySyncRmTransactionManager extends AbstractArmySyncTransactionManager implements ArmySyncTransactionManager {

    public static ArmySyncRmTransactionManager create(
            final SyncTransactionManager transactionManager,
            final SyncSessionFactory sessionFactory) {
        Assert.notNull(transactionManager, "transactionManager required");
        Assert.notNull(sessionFactory, "sessionFactory required");
        Assert.isTrue(!sessionFactory.isProxy(), "sessionFactory must not be a proxy");
        return new ArmySyncRmTransactionManager(transactionManager, sessionFactory);
    }

    private final SyncTransactionManager transactionManager;

    private final Supplier<SyncSessionFactory.RmSessionBuilder> rmSessionBuilderSupplier;

    private final SyncSessionFactory sessionFactoryProxy;

    private final SyncSessionContext sessionContext;

    private boolean useTransactionName;

    private boolean useTransactionLabel;

    private boolean useDataSourceTimeout;

    private boolean useDatabaseSessionName;

    private ArmySyncRmTransactionManager(
            final SyncTransactionManager transactionManager,
            final SyncSessionFactory sessionFactory) {
        this.transactionManager = transactionManager;
        this.rmSessionBuilderSupplier = sessionFactory::rmBuilder;
        this.sessionFactoryProxy = sessionFactory.newProxy();

        this.sessionContext = SpringSyncSessionContext.create(this.sessionFactoryProxy);
    }


    public SyncSessionFactory getSessionFactory() {
        return this.sessionFactoryProxy.unwrap();
    }

    public SyncSessionContext getSessionContext() {
        return this.sessionContext;
    }

    public boolean isUseTransactionName() {
        return this.useTransactionName;
    }

    public ArmySyncRmTransactionManager setUseTransactionName(boolean useTransactionName) {
        this.useTransactionName = useTransactionName;
        return this;
    }

    public boolean isUseTransactionLabel() {
        return this.useTransactionLabel;
    }

    public ArmySyncRmTransactionManager setUseTransactionLabel(boolean useTransactionLabel) {
        this.useTransactionLabel = useTransactionLabel;
        return this;
    }

    public boolean isUseDataSourceTimeout() {
        return this.useDataSourceTimeout;
    }

    public ArmySyncRmTransactionManager setUseDataSourceTimeout(boolean useDataSourceTimeout) {
        this.useDataSourceTimeout = useDataSourceTimeout;
        return this;
    }

    public boolean isUseDatabaseSessionName() {
        return this.useDatabaseSessionName;
    }

    public ArmySyncRmTransactionManager setUseDatabaseSessionName(boolean useDatabaseSessionName) {
        this.useDatabaseSessionName = useDatabaseSessionName;
        return this;
    }

    @Nullable
    @Override
    public SyncSession tryCurrentSession() {
        return this.sessionContext.tryCurrentSession();
    }

    @Override
    protected Object doGetTransaction(final TransactionDefinition definition) throws TransactionException {
        final RmTransactionObject txObject = new RmTransactionObject();
        final SyncRmSession session;

        session = (SyncRmSession) TransactionSynchronizationManager.getResource(this.sessionFactoryProxy);
        if (session != null) {
            txObject.setSession(session);
        }
        return txObject;
    }

    @Override
    protected boolean isExistingTransaction(final Object transaction) throws TransactionException {
        final SyncRmSession session = ((RmTransactionObject) transaction).session;
        return session != null && session.inTransaction();
    }

    @Override
    protected boolean isNeedSuspend(final Object transaction) throws TransactionException {
        return ((RmTransactionObject) transaction).session != null;
    }

    @Override
    protected void doGetSessionForPropagationSupport(final Object transaction,
                                                     final TransactionDefinition definition)
            throws TransactionException {
        final RmTransactionObject txObject = (RmTransactionObject) transaction;
        if (txObject.session != null) {
            throw new IllegalTransactionStateException("session non-null.");
        }

        final SyncRmSession session;
        try {

            final TransactionOption option = TransactionOption.option(null, definition.isReadOnly());

            session = createSession(definition.getName(), definition.isReadOnly(),
                    timeoutMillis(definition.getTimeout()), option);

        } catch (SessionException e) {
            throw SpringUtils.wrapSessionError(e);
        }
        bindSession(txObject, session);
    }


    @Override
    protected void doBegin(final Object transaction, final TransactionDefinition definition)
            throws TransactionException {
        final RmTransactionObject txObject = (RmTransactionObject) transaction;

        if (txObject.session != null) {
            throw new IllegalTransactionStateException("army support only nested transaction with save points");
        }

        // 1. get transaction options
        final String txLabel;
        txLabel = definition.getName();

        final boolean readOnly;
        readOnly = definition.isReadOnly();

        final int timeoutMillis;
        timeoutMillis = timeoutMillis(definition.getTimeout());

        // 2. create session
        final SyncRmSession session;
        try {
            // 3. create transaction option
            final TransactionOption.Builder txOptionBuilder;
            txOptionBuilder = TransactionOption.builder()
                    .option(Option.READ_ONLY, readOnly);

            if (txLabel != null) {
                if (this.useTransactionLabel) {
                    txOptionBuilder.option(Option.LABEL, txLabel);
                }
                if (this.useTransactionName) {
                    txOptionBuilder.option(Option.NAME, txLabel);
                }
            }

            if (timeoutMillis > 0L) {
                txOptionBuilder.option(Option.TIMEOUT_MILLIS, timeoutMillis);
            }

            final int isolationLevel;
            isolationLevel = definition.getIsolationLevel();

            if (isolationLevel != TransactionDefinition.ISOLATION_DEFAULT) {
                txOptionBuilder.option(Option.ISOLATION, SpringUtils.toArmyIsolation(isolationLevel));
            }

            session = createSession(txLabel, readOnly, timeoutMillis, txOptionBuilder.build());
        } catch (SessionException e) {
            throw SpringUtils.wrapSessionError(e);
        }

        try {

            if (this.transactionManager.inTransaction()) {
                // enlist to transaction manager
                this.transactionManager.enlist(session, true);

                if (!session.inTransaction()) {
                    String m = String.format("enlist rm %s failed,%s don't start rm transaction for transaction label[%s]",
                            session, this.transactionManager, txLabel);
                    throw new TransactionUsageException(m);
                }
            } else {
                session.start(this.transactionManager.newOneBranchXid(), RmSession.TM_NO_FLAGS);
            }

            // bind current session
            bindSession(txObject, session);

        } catch (SessionException e) {
            closeResource(session, e);
            throw SpringUtils.wrapSessionError(e);
        } catch (TransactionUsageException e) {
            closeResource(session, e);
            throw e;
        }
    }

    @Override
    protected void doCommit(final DefaultTransactionStatus status) throws TransactionException {
        final RmTransactionObject txObject;
        txObject = (RmTransactionObject) status.getTransaction();
        final SyncRmSession session = txObject.session;
        if (session == null) {
            throw SpringUtils.transactionNoSession();
        } else if (!session.inTransaction()) {
            throw SpringUtils.unexpectedTransactionEnd(session);
        }

        final Xid xid = getXid(session);

        if (this.transactionManager.inTransaction()) {
            this.transactionManager.branchWorkDone(xid);
        } else {
            try {
                session.end(xid, RmSession.TM_SUCCESS, Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }

            try {
                session.commit(xid, RmSession.TM_ONE_PHASE, Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }
        }


    }


    @Override
    protected void doRollback(final DefaultTransactionStatus status) throws TransactionException {
        final RmTransactionObject txObject;
        txObject = (RmTransactionObject) status.getTransaction();
        final SyncRmSession session = txObject.session;
        if (session == null) {
            throw SpringUtils.transactionNoSession();
        } else if (!session.inTransaction()) {
            throw SpringUtils.unexpectedTransactionEnd(session);
        }

        final Xid xid = getXid(session);

        if (this.transactionManager.inTransaction()) {
            this.transactionManager.branchWorkRollback(xid);
            return;
        }

        Throwable error = null;
        try {
            session.end(xid, RmSession.TM_FAIL, Option.EMPTY_FUNC);
        } catch (Throwable e) {
            error = e;
        }

        try {
            session.rollback(xid, Option.EMPTY_FUNC);
        } catch (Throwable e) {
            if (error == null) {
                error = e;
            } else {
                error.addSuppressed(e);
            }
        }

        if (error != null) {
            if (error instanceof SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            } else {
                String m = String.format("transaction rollback failed,%s", session);
                throw new TransactionSystemException(m, error);
            }
        }

    }

    @Override
    protected void doSetRollbackOnly(DefaultTransactionStatus status) throws TransactionException {
        final RmTransactionObject txObject;
        txObject = (RmTransactionObject) status.getTransaction();
        final SyncRmSession session = txObject.session;
        if (session == null) {
            throw SpringUtils.transactionNoSession();
        }

        session.markRollbackOnly();
    }

    @Override
    protected Object doSuspend(Object transaction) throws TransactionException {
        final RmTransactionObject txObject;
        txObject = (RmTransactionObject) transaction;
        if (txObject.session == null) {
            throw SpringUtils.transactionNoSession();
        }
        TransactionSynchronizationManager.unbindResource(this.sessionFactoryProxy);
        return txObject.suspend();
    }

    @Override
    protected void doResume(@Nullable Object transaction, Object suspendedResources) throws TransactionException {
        final SyncSessionFactory sessionFactory = this.sessionFactoryProxy;
        if (TransactionSynchronizationManager.hasResource(sessionFactory)) {
            // From non-transactional code running in active transaction synchronization
            // -> can be safely removed, will be closed on transaction completion.
            TransactionSynchronizationManager.unbindResource(sessionFactory);
        }

        final SyncRmSession session = (SyncRmSession) suspendedResources;
        if (transaction != null) {
            final RmTransactionObject txObject = (RmTransactionObject) transaction;
            txObject.setSession(session);
        }

        TransactionSynchronizationManager.bindResource(sessionFactory, session);
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {

        final SyncSessionFactory sessionFactory = this.sessionFactoryProxy;
        if (TransactionSynchronizationManager.hasResource(sessionFactory)) {
            TransactionSynchronizationManager.unbindResource(sessionFactory);
        }

        final RmTransactionObject txObject = (RmTransactionObject) transaction;
        final SyncRmSession session = txObject.session;
        if (session != null) {
            // session will be closed in TransactionManager.
            txObject.session = null;
            if (!this.transactionManager.inTransaction()) {
                session.close();
            }
        }


    }


    private SyncRmSession createSession(final @Nullable String name, final boolean readOnly, final int timeoutMillis,
                                        final @Nullable TransactionOption option) {
        return this.rmSessionBuilderSupplier.get()
                .name(name)
                .readonly(readOnly)
                .transactionOption(option)
                .dataSourceOption(Option.NAME, this.useDatabaseSessionName ? name : null)
                .dataSourceOption(Option.TIMEOUT_MILLIS,
                        (timeoutMillis > 0 && this.useDataSourceTimeout) ? timeoutMillis : null)

                .build();
    }


    private void bindSession(final RmTransactionObject txObject, final SyncRmSession session) {
        try {
            // Must use the proxy, not the original factory: the RM/XA manager binds a
            // SyncRmSession under this proxy key, while a local transaction manager
            // binds a SyncLocalSession under the original factory key. A distinct proxy
            // identity prevents the two bindings from conflicting in
            // TransactionSynchronizationManager.
            TransactionSynchronizationManager.bindResource(this.sessionFactoryProxy, session);
        } catch (RuntimeException | Error ex) {
            closeResource(session, ex);
            throw ex;
        }
        txObject.setSession(session);
    }


    private static Xid getXid(final SyncRmSession session) {
        final TransactionInfo info = session.transactionInfo();
        return info.nonNullOf(Option.XID);
    }


    private static final class RmTransactionObject implements SavepointManager, SmartTransactionObject {

        private SyncRmSession session;

        private RmTransactionObject() {
        }


        private void setSession(final SyncRmSession session) {
            if (this.session != null) {
                throw new IllegalStateException("session non-null.");
            }
            this.session = session;
        }

        private SyncRmSession suspend() {
            final SyncRmSession session = this.session;
            if (session == null) {
                throw new IllegalStateException("no session , couldn't suspend.");
            }
            this.session = null;
            return session;
        }


        /*################################## blow SavepointManager method ##################################*/

        @Override
        public Object createSavepoint() throws TransactionException {
            final SyncRmSession session = this.session;
            if (session == null) {
                throw SpringUtils.transactionNoSession();
            }
            try {
                return session.setSavePoint(Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }
        }

        @Override
        public void rollbackToSavepoint(Object savepoint) throws TransactionException {
            final SyncRmSession session = this.session;
            if (session == null) {
                throw SpringUtils.transactionNoSession();
            }
            try {
                session.rollbackToSavePoint(savepoint, Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }
        }

        @Override
        public void releaseSavepoint(Object savepoint) throws TransactionException {
            final SyncRmSession session = this.session;
            if (session == null) {
                throw SpringUtils.transactionNoSession();
            }
            try {
                session.releaseSavePoint(savepoint, Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }
        }


        @Override
        public boolean isRollbackOnly() {
            final SyncRmSession session = this.session;
            return session != null && session.isRollbackOnly();
        }

        @Override
        public void flush() {
//            final LocalSession session = this.session;
//            if (session != null) {
//
//            }
        }


    }//ArmyTransactionObject

}
