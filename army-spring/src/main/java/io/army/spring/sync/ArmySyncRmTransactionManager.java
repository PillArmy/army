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
import io.army.spring.SpringUtils;
import io.army.transaction.Isolation;
import io.army.transaction.TransactionOption;
import io.army.transaction.Xid;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.SavepointManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionUsageException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

import java.util.function.Supplier;

/// # ArmySyncRmTransactionManager
///
/// Army's per-RM XA transaction manager for one `SyncSessionFactory`.
///
/// One instance manages `SyncRmSession` instances for one factory and participates
/// in the global transaction owned by a `SyncXaTransactionManager`.
///
/// ## Two modes
///
/// - **Participating**: `transactionManager.inTransaction()` is true. `doBegin`
///   calls `enlist(session, true)`, so the TM owns the branch and closes the
///   session. `doCommit` / `doRollback` only call `branchWorkDone` /
///   `branchWorkRollback`.
/// - **Standalone**: no global transaction. `doBegin` starts a one-branch XA
///   transaction with `start(generateFirstOSI(-1), TM_NO_FLAGS)`, and `doCommit` /
///   `doRollback` end and commit/roll back the branch themselves.
///
/// ## Why the wrapper factory key
///
/// `TransactionSynchronizationManager` binds by factory identity. A local
/// transaction manager binds a `SyncLocalSession` under the original factory; this
/// manager binds a `SyncRmSession` under `sessionFactoryProxy`, so the two
/// bindings can coexist in the same thread.
///
/// ## Transaction synchronization
///
/// In participating mode this manager does not support Spring's
/// `TransactionSynchronization` callbacks. The outer `ArmySyncTmTransactionManager`
/// has already activated the thread-level synchronization, so the status created
/// here is not a new synchronization. `afterCommit` / `afterCompletion` therefore
/// are not triggered when a branch completes; they fire once, from the outer
/// manager, after the global transaction commits or rolls back.
///
/// This manager touches `TransactionSynchronizationManager` only for session
/// resource binding (`bindResource` / `unbindResource`), never for callback
/// registration.
///
/// ## Session ownership
///
/// In participating mode the TM closes an enlisted session. In standalone mode
/// this manager closes it. A support session (`PROPAGATION_SUPPORTS` without a
/// transaction) is never enlisted, so this manager closes it even while a global
/// transaction is active.
///
/// ## Usage
///
/// ```java
/// ArmySyncTmTransactionManager tm;
/// tm = ArmySyncTmTransactionManager.create();
///
/// ArmySyncRmTransactionManager rmManager;
/// rmManager = ArmySyncRmTransactionManager.create(tm, sessionFactory);
/// ```
///
/// @since 0.6.8
public final class ArmySyncRmTransactionManager extends AbstractArmySyncTransactionManager implements ArmySyncTransactionManager {

    /// Create an RM transaction manager for one session factory.
    ///
    /// The factory must not be a wrapper; this manager creates its own wrapper for
    /// thread binding.
    ///
    /// @see ArmySyncTmTransactionManager#create()
    public static ArmySyncRmTransactionManager create(
            final SyncXaTransactionManager transactionManager,
            final SyncSessionFactory sessionFactory) {
        Assert.notNull(transactionManager, "transactionManager required");
        Assert.notNull(sessionFactory, "sessionFactory required");
        Assert.isTrue(!sessionFactory.isWrapper(), "sessionFactory must not be a wrapper");
        return new ArmySyncRmTransactionManager(transactionManager, sessionFactory);
    }

    private final SyncXaTransactionManager transactionManager;

    private final Supplier<SyncSessionFactory.RmSessionBuilder> rmSessionBuilderSupplier;

    /// Wrapper factory identity under which the current `SyncRmSession` is bound.
    ///
    /// @see #bindSession(RmTransactionObject, SyncRmSession)
    private final SyncSessionFactory sessionFactoryWrapper;

    private final SyncSessionContext sessionContext;

    private boolean useTransactionName;

    private boolean useTransactionLabel;

    private boolean useDataSourceTimeout;

    private boolean useDatabaseSessionName;

    /// Create the manager and its thread-binding wrapper. Use {@link #create} instead.
    ///
    /// @see #create(SyncXaTransactionManager, SyncSessionFactory)
    private ArmySyncRmTransactionManager(
            final SyncXaTransactionManager transactionManager,
            final SyncSessionFactory sessionFactory) {
        this.transactionManager = transactionManager;
        this.rmSessionBuilderSupplier = sessionFactory::rmBuilder;
        this.sessionFactoryWrapper = sessionFactory.newWrapper();

        this.sessionContext = SpringSyncSessionContext.create(this.sessionFactoryWrapper);
    }


    /// Return the original session factory, not the thread-binding wrapper.
    ///
    /// @see #create(SyncXaTransactionManager, SyncSessionFactory)
    public SyncSessionFactory getSessionFactory() {
        return this.sessionFactoryWrapper.unwrap();
    }

    /// Return the Spring-backed session context of this manager.
    ///
    /// @see #tryCurrentSession()
    public SyncSessionContext getSessionContext() {
        return this.sessionContext;
    }

    /// Return whether the transaction definition name is passed as `Option.NAME`.
    ///
    /// @see #doBegin(Object, TransactionDefinition)
    public boolean isUseTransactionName() {
        return this.useTransactionName;
    }

    /// Set whether the transaction definition name is passed as `Option.NAME`.
    ///
    /// `Option.NAME` names the database transaction, while `Option.LABEL` only
    /// labels it; both may be enabled.
    ///
    /// @see #doBegin(Object, TransactionDefinition)
    public ArmySyncRmTransactionManager setUseTransactionName(boolean useTransactionName) {
        this.useTransactionName = useTransactionName;
        return this;
    }

    /// Return whether the transaction definition name is passed as `Option.LABEL`.
    ///
    /// @see #doBegin(Object, TransactionDefinition)
    public boolean isUseTransactionLabel() {
        return this.useTransactionLabel;
    }

    /// Set whether the transaction definition name is passed as `Option.LABEL`.
    ///
    /// @see #doBegin(Object, TransactionDefinition)
    public ArmySyncRmTransactionManager setUseTransactionLabel(boolean useTransactionLabel) {
        this.useTransactionLabel = useTransactionLabel;
        return this;
    }

    /// Return whether the transaction timeout is also applied to the data source.
    ///
    /// @see #createSession(String, boolean, int, TransactionOption)
    public boolean isUseDataSourceTimeout() {
        return this.useDataSourceTimeout;
    }

    /// Set whether the transaction timeout is also applied to the data source.
    ///
    /// When enabled, `createSession` passes `Option.TIMEOUT_MILLIS` to
    /// `dataSourceOption`.
    ///
    /// @see #createSession(String, boolean, int, TransactionOption)
    public ArmySyncRmTransactionManager setUseDataSourceTimeout(boolean useDataSourceTimeout) {
        this.useDataSourceTimeout = useDataSourceTimeout;
        return this;
    }

    /// Return whether the session name is also applied to the data source.
    ///
    /// @see #createSession(String, boolean, int, TransactionOption)
    public boolean isUseDatabaseSessionName() {
        return this.useDatabaseSessionName;
    }

    /// Set whether the session name is also applied to the data source.
    ///
    /// When enabled, `createSession` passes `Option.NAME` to `dataSourceOption`.
    ///
    /// @see #createSession(String, boolean, int, TransactionOption)
    public ArmySyncRmTransactionManager setUseDatabaseSessionName(boolean useDatabaseSessionName) {
        this.useDatabaseSessionName = useDatabaseSessionName;
        return this;
    }

    /// Return the session bound to the current thread, if any.
    ///
    /// @see SpringSyncSessionContext#tryCurrentSession()
    @Nullable
    @Override
    public SyncSession tryCurrentSession() {
        return this.sessionContext.tryCurrentSession();
    }

    @Override
    protected Object doGetTransaction(final TransactionDefinition definition) throws TransactionException {
        final RmTransactionObject txObject = new RmTransactionObject();
        final SyncRmSession session;

        session = (SyncRmSession) TransactionSynchronizationManager.getResource(this.sessionFactoryWrapper);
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
            throw SpringUtils.transactionNotSuspend(definition.getName());
        }

        final SyncRmSession session;
        try {
            final Isolation isolation;
            isolation = SpringUtils.toArmyIsolation(definition.getIsolationLevel());

            final TransactionOption option;
            option = TransactionOption.option(isolation, definition.isReadOnly());

            session = createSession(definition.getName(), definition.isReadOnly(),
                    timeoutMillis(definition.getTimeout()), option);

        } catch (RuntimeException e) {
            throw SpringUtils.txSystemInvokeError("create session", e, definition.getName());
        }
        bindSession(txObject, session);
    }


    @Override
    protected void doBegin(final Object transaction, final TransactionDefinition definition)
            throws TransactionException {
        final RmTransactionObject txObject = (RmTransactionObject) transaction;

        if (txObject.session != null) {
            throw SpringUtils.transactionNotSuspend(definition.getName());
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
        } catch (RuntimeException e) {
            throw SpringUtils.txSystemInvokeError("create session", e, definition.getName());
        }

        try {

            if (this.transactionManager.inTransaction()) {
                // enlist to transaction manager
                this.transactionManager.enlist(session, true);
                txObject.enlisted = true;

                if (!session.inTransaction()) {
                    String m = String.format("enlist rm %s failed,%s don't start rm transaction for transaction label[%s]",
                            session, this.transactionManager, txLabel);
                    throw new TransactionUsageException(m);
                }
            } else {
                session.start(Xid.generateFirstOSI(-1), RmSession.TM_NO_FLAGS);
            }


        } catch (RuntimeException e) {
            final RuntimeException error = SpringUtils.startTransactionError(e, txLabel);
            SpringUtils.closeResource(session, error);
            throw error;
        } catch (Error e) {
            SpringUtils.closeResource(session, e);
            throw e;
        }

        // bind current session
        bindSession(txObject, session);


    }

    @Override
    protected void doCommit(final DefaultTransactionStatus status) throws TransactionException {
        final RmTransactionObject txObject;
        txObject = (RmTransactionObject) status.getTransaction();
        final SyncRmSession session = txObject.session;

        if (session == null) {
            throw SpringUtils.transactionNoSession(status.getTransactionName());
        } else if (!session.inTransaction()) {
            throw SpringUtils.unexpectedTransactionEnd("commit", session, status.getTransactionName());
        }

        final Xid xid = getXid(session);

        if (this.transactionManager.inTransaction()) {
            this.transactionManager.branchWorkDone(xid);
            return;
        }

        try {
            session.end(xid, RmSession.TM_SUCCESS, Option.EMPTY_FUNC);
            txObject.onePhaseEndBeforeCommit = true;
        } catch (RuntimeException e) {
            throw SpringUtils.txSystemInvokeError("end", e, status.getTransactionName());
        }

        try {
            session.commit(xid, RmSession.TM_ONE_PHASE, Option.EMPTY_FUNC);
        } catch (RuntimeException e) {
            throw SpringUtils.txSystemInvokeError("commit", e, status.getTransactionName());
        }
    }


    @Override
    protected void doRollback(final DefaultTransactionStatus status) throws TransactionException {
        final RmTransactionObject txObject;
        txObject = (RmTransactionObject) status.getTransaction();
        final SyncRmSession session = txObject.session;

        if (session == null) {
            throw SpringUtils.transactionNoSession(status.getTransactionName());
        } else if (!session.inTransaction()) {
            throw SpringUtils.unexpectedTransactionEnd("rollback", session, status.getTransactionName());
        }

        final Xid xid = getXid(session);

        if (this.transactionManager.inTransaction()) {
            this.transactionManager.branchWorkRollback(xid);
            return;
        }

        RuntimeException error = null;

        if (!txObject.onePhaseEndBeforeCommit) {
            try {
                session.end(xid, RmSession.TM_FAIL, Option.EMPTY_FUNC);
            } catch (RuntimeException e) {
                error = SpringUtils.txSystemInvokeError("end", e, status.getTransactionName());
            }
        }


        try {
            session.rollback(xid, Option.EMPTY_FUNC);
        } catch (RuntimeException e) {
            final RuntimeException rollbackError;
            rollbackError = SpringUtils.txSystemInvokeError("rollback", e, status.getTransactionName());
            if (error == null) {
                error = rollbackError;
            } else {
                error.addSuppressed(rollbackError);
            }
        }

        if (error != null) {
            throw error;
        }

    }

    @Override
    protected void doSetRollbackOnly(DefaultTransactionStatus status) throws TransactionException {
        final RmTransactionObject txObject;
        txObject = (RmTransactionObject) status.getTransaction();
        final SyncRmSession session = txObject.session;

        if (session == null) {
            throw SpringUtils.transactionNoSession(status.getTransactionName());
        }

        session.markRollbackOnly();
    }

    @Override
    protected Object doSuspend(Object transaction) throws TransactionException {
        final RmTransactionObject txObject;
        txObject = (RmTransactionObject) transaction;

        if (txObject.session == null) {
            throw SpringUtils.transactionNoSession(null);
        }
        TransactionSynchronizationManager.unbindResource(this.sessionFactoryWrapper);
        return txObject.suspend();
    }

    @Override
    protected void doResume(@Nullable Object transaction, Object suspendedResources) throws TransactionException {
        final SyncSessionFactory sessionFactory = this.sessionFactoryWrapper;
        if (TransactionSynchronizationManager.hasResource(sessionFactory)) {
            // From non-transactional code running in active transaction synchronization
            // -> can be safely removed, will be closed on transaction completion.
            TransactionSynchronizationManager.unbindResource(sessionFactory);
        }

        final SyncRmSession session = (SyncRmSession) suspendedResources;
        TransactionSynchronizationManager.bindResource(sessionFactory, session);

        if (transaction != null) {
            final RmTransactionObject txObject = (RmTransactionObject) transaction;
            txObject.setSession(session);
        }

    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {

        final SyncSessionFactory sessionFactory = this.sessionFactoryWrapper;
        if (TransactionSynchronizationManager.hasResource(sessionFactory)) {
            TransactionSynchronizationManager.unbindResource(sessionFactory);
        }

        final RmTransactionObject txObject = (RmTransactionObject) transaction;
        final SyncRmSession session = txObject.session;

        if (session == null) {
            return;
        }

        // The TM closes a participating session; a support session was never
        // enlisted, so this manager must close it even inside a global transaction.
        final boolean close;
        close = !txObject.enlisted || !this.transactionManager.inTransaction();
        txObject.session = null;
        txObject.enlisted = false;

        if (close) {
            session.close();
        }

    }


    /// Build a `SyncRmSession` from the transaction settings.
    ///
    /// The name is applied to the session; the data-source name and timeout are
    /// applied only when `useDatabaseSessionName` / `useDataSourceTimeout` is
    /// enabled.
    ///
    /// @see #doBegin(Object, TransactionDefinition)
    /// @see #doGetSessionForPropagationSupport(Object, TransactionDefinition)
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


    /// Bind the session under the wrapper factory key and attach it to the
    /// transaction object.
    ///
    /// A binding failure closes the session before the exception is rethrown.
    ///
    /// @see #doBegin(Object, TransactionDefinition)
    /// @see #doGetSessionForPropagationSupport(Object, TransactionDefinition)
    /// @see #doResume(Object, Object)
    private void bindSession(final RmTransactionObject txObject, final SyncRmSession session) {
        try {
            // Must use the wrapper, not the original factory: the RM/XA manager binds a
            // SyncRmSession under this wrapper key, while a local transaction manager
            // binds a SyncLocalSession under the original factory key. A distinct wrapper
            // identity prevents the two bindings from conflicting in
            // TransactionSynchronizationManager.
            TransactionSynchronizationManager.bindResource(this.sessionFactoryWrapper, session);
        } catch (Throwable e) {
            SpringUtils.closeResource(session, e);
            throw e;
        }
        txObject.setSession(session);
    }


    /// Return the XA branch id of the current session.
    ///
    /// @see #doCommit(DefaultTransactionStatus)
    /// @see #doRollback(DefaultTransactionStatus)
    private static Xid getXid(final SyncRmSession session) {
        if (session.inTransaction()) {
            return session.transactionInfo().nonNullOf(Option.XID);
        }
        throw SpringUtils.unexpectedTransactionEnd("transactionInfo", session, session.name());
    }


    /// Transaction object handed to Spring, carrying the current `SyncRmSession`.
    ///
    /// @see #doGetTransaction(TransactionDefinition)
    private static final class RmTransactionObject implements SavepointManager, SmartTransactionObject {

        private SyncRmSession session;

        private boolean enlisted;

        private boolean onePhaseEndBeforeCommit;

        /// Create an empty transaction object.
        ///
        /// @see #doGetTransaction(TransactionDefinition)
        private RmTransactionObject() {
        }


        /// Attach the current session; a second session is rejected.
        ///
        /// @see #doGetTransaction(TransactionDefinition)
        /// @see #doBegin(Object, TransactionDefinition)
        /// @see #doResume(Object, Object)
        private void setSession(final SyncRmSession session) {
            if (this.session != null) {
                throw new IllegalStateException("session non-null.");
            }
            this.session = session;
        }

        /// Detach and return the current session.
        ///
        /// @see #doSuspend(Object)
        private SyncRmSession suspend() {
            final SyncRmSession session = this.session;
            if (session == null) {
                throw new IllegalStateException("no session , couldn't suspend.");
            }
            this.session = null;
            return session;
        }


        /*################################## blow SavepointManager method ##################################*/

        /// Create a savepoint on the current session.
        ///
        /// @see DefaultTransactionStatus#createAndHoldSavepoint()
        @Override
        public Object createSavepoint() throws TransactionException {
            final SyncRmSession session = this.session;
            if (session == null) {
                throw SpringUtils.transactionNoSession(null);
            }
            try {
                return session.setSavePoint(Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }
        }

        /// Roll back to the given savepoint.
        ///
        /// @see DefaultTransactionStatus#rollbackToHeldSavepoint()
        @Override
        public void rollbackToSavepoint(Object savepoint) throws TransactionException {
            final SyncRmSession session = this.session;
            if (session == null) {
                throw SpringUtils.transactionNoSession(null);
            }
            try {
                session.rollbackToSavePoint(savepoint, Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }
        }

        /// Release the given savepoint.
        ///
        /// @see DefaultTransactionStatus#releaseHeldSavepoint()
        @Override
        public void releaseSavepoint(Object savepoint) throws TransactionException {
            final SyncRmSession session = this.session;
            if (session == null) {
                throw SpringUtils.transactionNoSession(null);
            }
            try {
                session.releaseSavePoint(savepoint, Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }
        }


        /// Delegate the rollback-only check to the current session.
        ///
        /// @see SmartTransactionObject#isRollbackOnly()
        @Override
        public boolean isRollbackOnly() {
            final SyncRmSession session = this.session;
            return session != null && session.isRollbackOnly();
        }

        /// No-op: Army sessions flush through their own lifecycle.
        ///
        /// @see SmartTransactionObject#flush()
        @Override
        public void flush() {
//            final LocalSession session = this.session;
//            if (session != null) {
//
//            }
        }


    }//ArmyTransactionObject

}
