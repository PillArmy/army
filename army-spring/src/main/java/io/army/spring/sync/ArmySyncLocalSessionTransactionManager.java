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
import io.army.transaction.HandleMode;
import io.army.transaction.TransactionInfo;
import io.army.transaction.TransactionOption;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.transaction.*;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

/// # ArmySyncLocalSessionTransactionManager
///
/// Army's sync local transaction manager, extending
/// {@link AbstractArmySyncTransactionManager}.
///
/// ## Why this class exists
///
/// Many data access calls are **single-statement** operations: a lookup by primary key,
/// an `exists` check, a `count`. This is common in **read-heavy** services, where most
/// calls are reads rather than writes. Such operations do not need `BEGIN/COMMIT`,
/// and they do not need a transaction-level snapshot. This manager
/// gives such operations a session without a transaction through `PROPAGATION_SUPPORTS`:
///
/// - no outer transaction: a `SyncLocalSession` is created and bound, but no database
///   transaction is started;
/// - outer transaction exists: the scope joins it as usual;
/// - scope completes: the session is unbound and closed.
///
/// A real transaction is still used when the method needs one: multi-statement reads
/// that require a consistent snapshot, all writes, and methods that participate in an
/// outer transaction.
///
/// ## Differences from ArmySyncLocalTransactionManager
///
/// | Dimension | `ArmySyncLocalTransactionManager` | This class |
/// | --- | --- | --- |
/// | `PROPAGATION_SUPPORTS` without transaction | No session; the scope runs with an empty status | Binds a support session without starting a database transaction |
/// | Nested scopes | The bound session is not suspended before a new scope | The bound session is suspended and restored around the new scope |
/// | Isolation validation | Requires equality | Requires compatibility: the existing level must be at least as strong as the requested one |
/// | `PROPAGATION_NOT_SUPPORTED` | The suspended session cannot be restored | The suspended session is restored |
/// | Support session release | Not applicable | Released when the scope completes |
///
/// Isolation and read-only validation is opt-in. Both `validateExistingTransaction`
/// and `validateExistingTransactionForSupports` default to `false`.
///
/// ## Differences from AbstractPlatformTransactionManager
///
/// Spring's base class defines the transaction workflow but knows nothing about Army
/// sessions. This class supplies the local-session lifecycle: a support session for
/// `PROPAGATION_SUPPORTS` without a transaction, a real local transaction for
/// `REQUIRED` / `REQUIRES_NEW` / `NESTED`, session suspension and restoration for
/// nested scopes, and session release at scope completion.
///
/// ## Usage
///
/// ```java
/// ArmySyncLocalSessionTransactionManager manager;
/// manager = ArmySyncLocalSessionTransactionManager.create(sessionFactory);
/// manager.setValidateExistingTransaction(true);
/// manager.setValidateExistingTransactionForSupports(true);
/// ```
///
/// Both validation flags default to `false`. Enable both in production so an
/// incompatible inner definition fails fast instead of silently inheriting the
/// outer transaction's isolation.
///
/// Single-statement read:
///
/// ```java
/// @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
/// public User findUser(long userId) {
///     return this.userDao.findById(userId);
/// }
/// ```
///
/// Programmatic form, with a `TransactionTemplate` configured with this manager:
///
/// ```java
/// final User user;
/// user = this.transactionTemplate.executeSingle(true,
///         _ -> this.userDao.findById(userId));
///
/// final User requiredUser;
/// requiredUser = this.transactionTemplate.executeSingleNoNull(true,
///         _ -> this.userDao.getById(userId));
/// ```
///
/// The support session is bound for the DAO, but no database transaction is started.
/// If the method is called inside a write transaction, it joins that transaction instead.
///
/// @since 0.6.8
public final class ArmySyncLocalSessionTransactionManager extends AbstractArmySyncTransactionManager
        implements InitializingBean {

    public static ArmySyncLocalSessionTransactionManager create(SyncSessionFactory sessionFactory) {
        Assert.notNull(sessionFactory, "sessionFactory required");
        return new ArmySyncLocalSessionTransactionManager(sessionFactory);
    }

    private final SyncSessionFactory sessionFactory;

    private final SyncSessionContext sessionContext;

    private boolean useTransactionName;

    private boolean useTransactionLabel;

    private boolean useDataSourceTimeout;

    private boolean useDatabaseSessionName;


    /// private constructor
    private ArmySyncLocalSessionTransactionManager(SyncSessionFactory sessionFactory) {
        this.sessionFactory = sessionFactory;
        this.sessionContext = SpringSyncSessionContext.create(sessionFactory);
    }


    @Override
    public void afterPropertiesSet() {
        // register transaction manager for read-write splitting
        //TransactionDefinitionHolder.registerTransactionManager(this.beanName, this.useSavepointForNestedTransaction());
    }


    @Nullable
    @Override
    public SyncSession tryCurrentSession() {
        return this.sessionContext.tryCurrentSession();
    }


    public SyncSessionFactory getSessionFactory() {
        return this.sessionFactory;
    }

    public SyncSessionContext getSessionContext() {
        return this.sessionContext;
    }

    public boolean isUseTransactionName() {
        return this.useTransactionName;
    }

    public ArmySyncLocalSessionTransactionManager setUseTransactionName(boolean useTransactionName) {
        this.useTransactionName = useTransactionName;
        return this;
    }

    public boolean isUseTransactionLabel() {
        return this.useTransactionLabel;
    }

    public ArmySyncLocalSessionTransactionManager setUseTransactionLabel(boolean useTransactionLabel) {
        this.useTransactionLabel = useTransactionLabel;
        return this;
    }

    public boolean isUseDataSourceTimeout() {
        return this.useDataSourceTimeout;
    }

    public ArmySyncLocalSessionTransactionManager setUseDataSourceTimeout(boolean useDataSourceTimeout) {
        this.useDataSourceTimeout = useDataSourceTimeout;
        return this;
    }

    public boolean isUseDatabaseSessionName() {
        return this.useDatabaseSessionName;
    }

    public ArmySyncLocalSessionTransactionManager setUseDatabaseSessionName(boolean useDatabaseSessionName) {
        this.useDatabaseSessionName = useDatabaseSessionName;
        return this;
    }


    /*################################## blow AbstractArmySyncTransactionManager template method ##################################*/

    @Override
    protected Object doGetTransaction(final TransactionDefinition definition) throws TransactionException {
        final LocalTransactionObject txObject = new LocalTransactionObject();
        final SyncLocalSession session;
        session = (SyncLocalSession) TransactionSynchronizationManager.getResource(this.sessionFactory);
        if (session != null) {
            txObject.setSession(session);
        }
        return txObject;
    }

    @Override
    protected boolean isExistingTransaction(final Object transaction) throws TransactionException {
        final SyncLocalSession session = ((LocalTransactionObject) transaction).session;
        return session != null && session.inTransaction();
    }

    @Override
    protected boolean isNeedSuspend(final Object transaction) throws TransactionException {
        return ((LocalTransactionObject) transaction).session != null;
    }

    @Override
    protected void doGetSessionForPropagationSupport(final Object transaction, final TransactionDefinition definition)
            throws TransactionException {
        final LocalTransactionObject txObject = (LocalTransactionObject) transaction;
        if (txObject.session != null) {
            throw new IllegalTransactionStateException("session non-null.");
        }

        final SyncLocalSession session;
        try {
            session = createSession(definition.getName(), definition.isReadOnly(),
                    timeoutMillis(definition.getTimeout()));
        } catch (SessionException e) {
            throw SpringUtils.wrapSessionError(e);
        }
        bindSession(txObject, session);
    }


    @Override
    protected void doBegin(final Object transaction, final TransactionDefinition definition)
            throws TransactionException {
        final LocalTransactionObject txObject = (LocalTransactionObject) transaction;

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
        final SyncLocalSession session;
        try {
            session = createSession(txLabel, readOnly, timeoutMillis);
        } catch (SessionException e) {
            throw SpringUtils.wrapSessionError(e);
        }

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

            // 4. start transaction
            final TransactionInfo info;
            info = session.startTransaction(txOptionBuilder.build(), HandleMode.ERROR_IF_EXISTS);

            assert info.inTransaction();

            // 5. bind current session
            bindSession(txObject, session);

        } catch (SessionException e) {
            closeSession(session, e);
            throw SpringUtils.wrapSessionError(e);
        }
    }

    @Override
    protected void doCommit(final DefaultTransactionStatus status) throws TransactionException {
        final LocalTransactionObject txObject;
        txObject = (LocalTransactionObject) status.getTransaction();
        final SyncLocalSession session = txObject.session;
        if (session == null) {
            throw SpringUtils.transactionNoSession();
        } else if (session.hasTransactionInfo()) {
            try {
                session.commit(Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }
        } else {
            // application developer end transaction by SyncLocalSession api
            throw SpringUtils.unexpectedTransactionEnd(session);
        }


    }

    @Override
    protected void doRollback(final DefaultTransactionStatus status) throws TransactionException {
        final LocalTransactionObject txObject;
        txObject = (LocalTransactionObject) status.getTransaction();
        final SyncLocalSession session = txObject.session;
        if (session == null) {
            throw SpringUtils.transactionNoSession();
        } else if (session.hasTransactionInfo()) {
            try {
                session.rollback(Option.EMPTY_FUNC);
            } catch (SessionException e) {
                throw SpringUtils.wrapSessionError(e);
            }
        } else {
            // application developer end transaction by SyncLocalSession api
            throw SpringUtils.unexpectedTransactionEnd(session);
        }

    }

    @Override
    protected void doSetRollbackOnly(final DefaultTransactionStatus status) throws TransactionException {
        final LocalTransactionObject txObject;
        txObject = (LocalTransactionObject) status.getTransaction();
        final SyncLocalSession session = txObject.session;
        if (session == null) {
            throw SpringUtils.transactionNoSession();
        }

        session.markRollbackOnly();
    }


    @Override
    protected Object doSuspend(final Object transaction) throws TransactionException {
        final LocalTransactionObject txObject = (LocalTransactionObject) transaction;
        if (txObject.session == null) {
            throw SpringUtils.transactionNoSession();
        }
        TransactionSynchronizationManager.unbindResource(this.sessionFactory);
        return txObject.suspend();
    }


    @Override
    protected void doResume(final @Nullable Object transaction, final Object suspendedResources)
            throws TransactionException {

        final SyncSessionFactory sessionFactory = this.sessionFactory;
        if (TransactionSynchronizationManager.hasResource(sessionFactory)) {
            // From non-transactional code running in active transaction synchronization
            // -> can be safely removed, will be closed on transaction completion.
            TransactionSynchronizationManager.unbindResource(sessionFactory);
        }

        final SyncLocalSession session = (SyncLocalSession) suspendedResources;
        if (transaction != null) {
            final LocalTransactionObject txObject = (LocalTransactionObject) transaction;
            txObject.setSession(session);
        }

        TransactionSynchronizationManager.bindResource(sessionFactory, session);
    }

    @Override
    protected void doCleanupAfterCompletion(final Object transaction) {
        final LocalTransactionObject txObject = (LocalTransactionObject) transaction;

        final SyncSessionFactory sessionFactory = this.sessionFactory;
        if (TransactionSynchronizationManager.hasResource(sessionFactory)) {
            TransactionSynchronizationManager.unbindResource(sessionFactory);
        }

        final SyncLocalSession session = txObject.session;
        if (session == null) {
            return;
        }
        try {
            txObject.session = null;
            session.close();
        } catch (SessionException e) {
            throw SpringUtils.wrapSessionError(e);
        }
    }


    /*-------------------below private methods -------------------*/

    private SyncLocalSession createSession(final @Nullable String name, final boolean readOnly, final int timeoutMillis) {
        return this.sessionFactory.localBuilder()

                .name(name)
                .readonly(readOnly)
                .dataSourceOption(Option.NAME, this.useDatabaseSessionName ? name : null)
                .dataSourceOption(Option.TIMEOUT_MILLIS,
                        (timeoutMillis > 0 && this.useDataSourceTimeout) ? timeoutMillis : null)

                .build();
    }

    private static void closeSession(final SyncLocalSession session, final Throwable cause) {
        try {
            session.close();
        } catch (RuntimeException closeEx) {
            cause.addSuppressed(closeEx);
        }
    }

    private void bindSession(final LocalTransactionObject txObject, final SyncLocalSession session) {
        try {
            TransactionSynchronizationManager.bindResource(this.sessionFactory, session);
        } catch (RuntimeException | Error ex) {
            closeSession(session, ex);
            throw ex;
        }
        txObject.setSession(session);
    }

    private int timeoutMillis(final int timeoutSeconds) {

        final long timeoutMillis;
        if (timeoutSeconds == TransactionDefinition.TIMEOUT_DEFAULT) {
            timeoutMillis = getDefaultTimeout() * 1000L;
        } else if (timeoutSeconds > 0) {
            timeoutMillis = timeoutSeconds * 1000L;
        } else {
            timeoutMillis = 0L;
        }

        if (timeoutMillis > Integer.MAX_VALUE) {
            throw new TransactionUsageException("timeout milliseconds greater than Integer.MAX_VALUE");
        }
        return (int) timeoutMillis;
    }

    private static final class LocalTransactionObject implements SavepointManager, SmartTransactionObject {

        private SyncLocalSession session;

        private LocalTransactionObject() {
        }


        private void setSession(final SyncLocalSession session) {
            if (this.session != null) {
                throw new IllegalStateException("session non-null.");
            }
            this.session = session;
        }

        private SyncLocalSession suspend() {
            final SyncLocalSession session = this.session;
            if (session == null) {
                throw new IllegalStateException("no session , couldn't suspend.");
            }
            this.session = null;
            return session;
        }


        /*################################## blow SavepointManager method ##################################*/

        @Override
        public Object createSavepoint() throws TransactionException {
            final SyncLocalSession session = this.session;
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
            final SyncLocalSession session = this.session;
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
            final SyncLocalSession session = this.session;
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
            final SyncLocalSession session = this.session;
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
