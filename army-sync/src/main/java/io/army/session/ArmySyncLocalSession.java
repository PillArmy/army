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

package io.army.session;

import io.army.dialect.Database;
import io.army.executor.DriverSpiHolder;
import io.army.executor.SyncLocalExecutor;
import io.army.lang.Nullable;
import io.army.option.Option;
import io.army.result.ChildUpdateException;
import io.army.transaction.HandleMode;
import io.army.transaction.TransactionInfo;
import io.army.transaction.TransactionOption;
import io.army.util._Exceptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Function;

/// This class is a implementation of {@link SyncLocalSession}
///
/// @see ArmySyncSessionFactory
non-sealed class ArmySyncLocalSession extends ArmySyncSession implements SyncLocalSession {

    /// @see ArmySyncSessionFactory.LocalBuilder#createSession(String, boolean, Function)
    static ArmySyncLocalSession create(ArmySyncSessionFactory.LocalBuilder builder) {
        final ArmySyncLocalSession session;
        if (builder.inOpenDriverSpi()) {
            session = new OpenDriverSpiSession(builder);
        } else {
            session = new ArmySyncLocalSession(builder);
        }
        return session;
    }

    private static final Logger LOG = LoggerFactory.getLogger(ArmySyncLocalSession.class);

    private TransactionInfo transactionInfo;


    /// private constructor
    ///
    /// @see ArmySyncLocalSession#create(ArmySyncSessionFactory.LocalBuilder)
    private ArmySyncLocalSession(final ArmySyncSessionFactory.LocalBuilder builder) {
        super(builder);
        assert this.executor instanceof SyncLocalExecutor;
    }


    @Override
    public final boolean isRollbackOnly() {
        final TransactionInfo info = this.transactionInfo;
        return info != null && info.isRollbackOnly();
    }

    @Override
    public final void markRollbackOnly() {
        final TransactionInfo info = this.transactionInfo;
        if (info != null) {
            this.transactionInfo = TransactionInfo.markRollbackOnly(info);
        }
    }

    @Override
    public final boolean inTransaction() {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }

        final boolean inTx;
        if (this.factory.jdbcDriver || !(this instanceof DriverSpiHolder)) {
            // JDBC don't support to get the state from database client protocol.
            final TransactionInfo info = this.transactionInfo;
            inTx = info != null && info.inTransaction();
        } else {
            // due to session open driver spi to application developer, TransactionInfo probably error.
            inTx = this.executor.inTransaction(Option.EMPTY_FUNC);
        }
        return inTx;
    }

    @Override
    public final TransactionInfo transactionInfo() {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }
        final TransactionInfo info;
        info = this.transactionInfo;
        if (info != null) {
            return info;
        }
        try {
            return this.executor.transactionInfo(Option.EMPTY_FUNC);
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw ArmySession.wrapSessionError(e);
        }
    }

    @Override
    public final boolean isReadOnlyStatus() {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }
        final boolean readOnlyStatus;
        final TransactionInfo info;
        if (this.readonly) {
            readOnlyStatus = true;
        } else if ((info = this.transactionInfo) == null) {
            readOnlyStatus = false;
        } else {
            readOnlyStatus = info.inTransaction() && info.isReadOnly();
        }
        return readOnlyStatus;
    }

    @Override
    public final boolean hasTransactionInfo() {
        return this.transactionInfo != null;
    }

    @Override
    public final boolean hasMultiTransaction() {
        return this.executor.hasMultiTransaction();
    }

    @Override
    public final boolean supportsBranchInterleaving() {
        return this.executor.supportsBranchInterleaving();
    }

    @Override
    public final TransactionInfo startTransaction() {
        return startTransaction(TransactionOption.option(), HandleMode.ERROR_IF_EXISTS);
    }

    @Override
    public final TransactionInfo startTransaction(TransactionOption option) {
        return startTransaction(option, HandleMode.ERROR_IF_EXISTS);
    }


    @Override
    public final TransactionInfo startTransaction(final TransactionOption option, final HandleMode mode) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }

        final TransactionInfo existTransaction = this.transactionInfo;
        if (existTransaction != null) {
            switch (mode) {
                case ERROR_IF_EXISTS:
                    throw _Exceptions.existsTransaction(this);
                case COMMIT_IF_EXISTS: {
                    if (isRollbackOnly()) {
                        throw _Exceptions.rollbackOnlyTransaction(this);
                    }
                }
                break;
                case ROLLBACK_IF_EXISTS:
                    break;
                default:
                    throw _Exceptions.unexpectedEnum(mode);

            } //  switch

        } //    if (existTransaction != null)

        final TransactionInfo info;
        try {
            info = ((SyncLocalExecutor) this.executor).startTransaction(option, mode, Option.EMPTY_FUNC);
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }

        TransactionInfo.validateTransactionInfo(info, option);

        if (this.transactionInfo != null) {
            throw _Exceptions.concurrentModification(this);
        }
        this.transactionInfo = info;
        return info;
    }

    @Override
    public final void commit() {
        this.commit(Option.EMPTY_FUNC);
    }

    @Nullable
    @Override
    public final TransactionInfo commit(final Function<Option<?>, ?> optionFunc) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }
        if (isRollbackOnly()) {
            throw _Exceptions.rollbackOnlyTransaction(this);
        }

        final TransactionInfo oldInfo, newInfo;
        oldInfo = this.transactionInfo;

        try {
            newInfo = commitOrRollback(true, optionFunc);
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }

        if (this.transactionInfo != oldInfo) {
            throw _Exceptions.concurrentModification(this);
        }
        this.transactionInfo = newInfo;
        return newInfo;
    }


    @Override
    public final void commitIfExists() {
        commitIfExists(Option.EMPTY_FUNC);
    }

    @Nullable
    @Override
    public final TransactionInfo commitIfExists(final Function<Option<?>, ?> optionFunc) {
        if (this.transactionInfo != null) {
            return commit(optionFunc);
        }
        return null;
    }

    @Override
    public final void rollback() {
        rollback(Option.EMPTY_FUNC);
    }

    @Nullable
    @Override
    public final TransactionInfo rollback(final Function<Option<?>, ?> optionFunc) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }

        final TransactionInfo oldInfo, newInfo;
        oldInfo = this.transactionInfo;

        try {
            newInfo = commitOrRollback(false, optionFunc);
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }

        if (this.transactionInfo != oldInfo) {
            throw _Exceptions.concurrentModification(this);
        }
        this.transactionInfo = newInfo;
        return newInfo;
    }

    @Override
    public final void rollbackIfExists() {
        rollbackIfExists(Option.EMPTY_FUNC);
    }

    @Nullable
    @Override
    public final TransactionInfo rollbackIfExists(final Function<Option<?>, ?> optionFunc) {
        if (this.transactionInfo != null) {
            return rollback(optionFunc);
        }
        return null;
    }

    /*-------------------below protected template methods -------------------*/

    @Override
    protected final Logger getLogger() {
        return LOG;
    }


    @Override
    protected final TransactionInfo obtainTransactionInfo() {
        return this.transactionInfo;
    }

    @Override
    protected final void rollbackOnlyOnError(ChildUpdateException cause) {
        markRollbackOnly();
    }

    /*-------------------below private methods-------------------*/

    /// @see #commit(Function)
    /// @see #rollback(Function)
    @Nullable
    private TransactionInfo commitOrRollback(final boolean commit, final Function<Option<?>, ?> optionFunc) {
        final Boolean chain, release;
        if (optionFunc == Option.EMPTY_FUNC) {
            chain = release = null;
        } else {
            chain = Boolean.TRUE.equals(optionFunc.apply(Option.CHAIN));
            release = Boolean.TRUE.equals(optionFunc.apply(Option.RELEASE));
            if (Boolean.TRUE.equals(chain) && Boolean.TRUE.equals(release)) {
                throw _Exceptions.chainAndReleaseConflict();
            }
        }

        final Database database = this.factory.serverDatabase;
        switch (database) {
            case PostgreSQL: {
                if (release != null && release) {
                    throw _Exceptions.dontSupportRelease(database);
                }
            }
            break;
            case MySQL:
            default: // no-op
        }

        final TransactionInfo existingInfo = this.transactionInfo;

        final TransactionInfo newInfo;
        if (commit) {
            newInfo = ((SyncLocalExecutor) this.executor).commit(optionFunc, Option.EMPTY_FUNC);
        } else {
            newInfo = ((SyncLocalExecutor) this.executor).rollback(optionFunc, Option.EMPTY_FUNC);
        }

        switch (database) {
            case MySQL: {
                if (chain == null) {
                    assert newInfo == null; // fail,executor bug
                } else if (chain) {
                    assert newInfo != null && newInfo.inTransaction(); // fail,executor bug
                    assert newInfo != existingInfo;
                    assert newInfo.valueOf(Option.START_MILLIS) != null;
                } else if (release) {
                    assert newInfo == null; // fail,executor bug
                    releaseSession();
                }
            }
            break;
            case PostgreSQL: {
                if (chain == null) {
                    assert newInfo == null; // fail,executor bug
                } else {
                    assert newInfo != null && newInfo.inTransaction(); // fail,executor bug
                    assert newInfo != existingInfo;
                    assert newInfo.valueOf(Option.START_MILLIS) != null;
                }
            }
            break;
            default:
                assert newInfo == null; // fail,executor bug
        }

        return newInfo;
    }

    /*-------------------below inner class -------------------*/

    private static final class OpenDriverSpiSession extends ArmySyncLocalSession implements DriverSpiHolder {

        /// @see ArmySyncLocalSession#create(ArmySyncSessionFactory.LocalBuilder)
        private OpenDriverSpiSession(ArmySyncSessionFactory.LocalBuilder builder) {
            super(builder);
        }

        @Override
        public boolean isDriverAssignableTo(Class<?> spiClass) {
            return this.executor.isDriverAssignableTo(spiClass);
        }

        @Override
        public <T> T getDriverSpi(Class<T> spiClass) {
            return this.executor.getDriverSpi(spiClass);
        }


    } // OpenDriverSpiSession


}
