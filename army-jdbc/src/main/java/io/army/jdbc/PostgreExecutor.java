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

package io.army.jdbc;

import io.army.dialect.Database;
import io.army.dialect._Constant;
import io.army.executor.*;
import io.army.lang.Nullable;
import io.army.mapping.MappingType;
import io.army.option.Option;
import io.army.result.DataRecord;
import io.army.result.Direction;
import io.army.session.RmSession;
import io.army.session.RmSpec;
import io.army.session.SessionException;
import io.army.session.StreamOption;
import io.army.sqltype.DataType;
import io.army.sqltype.PgType;
import io.army.sqltype.SQLType;
import io.army.transaction.*;
import io.army.util.RmUtils;
import io.army.util._Exceptions;
import io.army.util._StringUtils;
import org.postgresql.util.PGobject;
import org.postgresql.util.PSQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.XAConnection;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.*;
import java.util.Base64;
import java.util.BitSet;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

///
/// This class is a implementation of {@link SyncExecutor} with postgre JDBC driver.
///
/// @since 0.6.0
abstract class PostgreExecutor extends JdbcExecutor {

    static SyncLocalExecutor localExecutor(JdbcExecutorFactory factory, Connection conn, String sessionName) {
        return new LocalExecutor(factory, conn, sessionName);
    }

    static SyncRmExecutor rmExecutor(JdbcExecutorFactory factory, final Object connObj, String sessionName) {
        final SyncRmExecutor executor;
        if (connObj instanceof Connection) {
            executor = new RmExecutor(factory, (Connection) connObj, sessionName);
        } else if (connObj instanceof XAConnection) {
            try {
                final XAConnection xaConn = (XAConnection) connObj;
                final Connection conn;
                conn = xaConn.getConnection();

                executor = new XaConnRmExecutor(factory, xaConn, conn, sessionName);
            } catch (SQLException e) {
                throw JdbcExecutor.wrapError(e);
            }
        } else {
            // no bug,never here
            throw new IllegalArgumentException();
        }
        return executor;
    }


    private static final Logger LOG = LoggerFactory.getLogger(PostgreExecutor.class);

    private static final Option<Boolean> DEFERRABLE = Option.from("DEFERRABLE", Boolean.class);

    /// private constructor
    private PostgreExecutor(JdbcExecutorFactory factory, Connection conn, String sessionName) {
        super(factory, conn, sessionName);
    }


    /// @see <a href="https://www.postgresql.org/docs/current/sql-set-transaction.html">SET TRANSACTION</a>
    /// @see <a href="https://www.postgresql.org/docs/current/runtime-config-client.html#GUC-TRANSACTION-ISOLATION">transaction_isolation</a>
    /// @see <a href="https://www.postgresql.org/docs/current/runtime-config-client.html#GUC-TRANSACTION-READ-ONLY">transaction_read_only</a>
    /// @see <a href="https://www.postgresql.org/docs/current/runtime-config-client.html#GUC-TRANSACTION-DEFERRABLE">transaction_deferrable</a>
    @Override
    public final TransactionInfo sessionTransactionCharacteristics(Function<Option<?>, ?> optionFunc, Function<Option<?>, ?> sessionFunc) {
        final StringBuilder builder = _StringUtils.builder()
                .append("SHOW")
                .append(_Constant.SPACE)
                .append("default_transaction_isolation") // for startLocalTransaction() method
                .append(_Constant.SEMICOLON)
                .append("SHOW")
                .append(_Constant.SPACE)
                .append("default_transaction_read_only")
                .append(_Constant.SEMICOLON)
                .append("SHOW")
                .append(_Constant.SPACE)
                .append("default_transaction_deferrable");

        final String sql = builder.toString();
        try (final Statement statement = this.conn.createStatement()) {

            printSqlIfNeed(this.factory, this.sessionName, LOG, sql);

            if (!statement.execute(sql)) {
                statement.getMoreResults(Statement.CLOSE_ALL_RESULTS);
                throw driverError();
            }
            final Isolation isolation;
            isolation = readIsolationAndClose(statement.getResultSet());

            final boolean readOnly, deferrable;
            readOnly = readBooleanFromMultiResult(statement);
            deferrable = readBooleanFromMultiResult(statement);

            return TransactionInfo.builder(inTransaction(Option.EMPTY_FUNC), isolation, readOnly)
                    .option(DEFERRABLE, deferrable)
                    .build();
        } catch (Exception e) {
            throw handleException(e);
        }
    }

    /// @see <a href="https://www.postgresql.org/docs/current/sql-set-transaction.html">SET TRANSACTION Statement</a>
    @Override
    public final void setTransactionCharacteristics(final TransactionOption option, Function<Option<?>, ?> sessionFunc) throws DataAccessException {
        final StringBuilder builder = new StringBuilder(35);
        builder.append("SET")
                .append(_Constant.SPACE)
                .append("SESSION")
                .append(_Constant.SPACE)
                .append("CHARACTERISTICS")
                .append(_Constant.SPACE_AS_SPACE)
                .append("TRANSACTION")
                .append(_Constant.SPACE);

        if (option.isReadOnly()) {
            builder.append(READ_ONLY);
        } else {
            builder.append(READ_WRITE);
        }

        final Isolation isolation;
        isolation = option.isolation();
        if (isolation != null) {
            builder.append(_Constant.SPACE_COMMA_SPACE)
                    .append("ISOLATION LEVEL")
                    .append(_Constant.SPACE);
            standardIsolation(isolation, builder);
        }

        appendDeferrable(option, builder);

        try (Statement statement = this.conn.createStatement()) {

            statement.executeUpdate(builder.toString());
        } catch (Exception e) {
            throw handleException(e);
        }

    }

    @Override
    final Logger getLogger() {
        return LOG;
    }


    final void bind(final PreparedStatement stmt, final int indexBasedOne, final MappingType type,
                    final DataType dataType, final Object value)
            throws SQLException {

        final PGobject pgObject;

        if (!(dataType instanceof SQLType)) {
            stmt.setObject(indexBasedOne, createPgObject(type, dataType, value));
        } else if (!(dataType instanceof PgType)) {
            throw mapMethodError(type, dataType);
        } else if (dataType.isArray()) {
            stmt.setObject(indexBasedOne, createPgObject(type, dataType, value));
        } else switch ((PgType) dataType) {
            case UUID: {
                if (!(value instanceof UUID)) {
                    throw beforeBindMethodError(type, dataType, value);
                }
                stmt.setObject(indexBasedOne, value);
            }
            break;
            case MONEY: {
                if (value instanceof String) {
                    stmt.setString(indexBasedOne, (String) value);
                } else if (value instanceof BigDecimal) {
                    stmt.setBigDecimal(indexBasedOne, (BigDecimal) value);
                } else {
                    throw beforeBindMethodError(type, dataType, value);
                }
            }
            break;
            case BIT:
            case VARBIT: {
                pgObject = new PGobject();

                pgObject.setType(dataType.typeName().toLowerCase(Locale.ROOT));

                if (value instanceof BitSet) {
                    pgObject.setValue(_StringUtils.bitSetToBitString((BitSet) value, true));
                } else if (value instanceof String) {
                    pgObject.setValue((String) value);
                } else {
                    throw beforeBindMethodError(type, dataType, value);
                }

                stmt.setObject(indexBasedOne, pgObject, Types.OTHER);
            }
            break;
            case JSON:
            case JSONB:

            case ACLITEM:
            case INTERVAL:

            case CIDR:
            case INET:
            case MACADDR8:
            case MACADDR:

            case BOX:
            case LSEG:
            case LINE:
            case PATH:
            case POINT:
            case CIRCLE:
            case POLYGON:

            case TSVECTOR:
            case TSQUERY:

            case INT4RANGE:
            case INT8RANGE:
            case NUMRANGE:
            case TSRANGE:
            case DATERANGE:
            case TSTZRANGE:

            case INT4MULTIRANGE:
            case INT8MULTIRANGE:
            case NUMMULTIRANGE:
            case TSMULTIRANGE:
            case DATEMULTIRANGE:
            case TSTZMULTIRANGE:

            case PG_LSN:
            case PG_SNAPSHOT:
            case XML:
            case JSONPATH:
                stmt.setObject(indexBasedOne, createPgObject(type, dataType, value));
                break;
            default:
                bindArmyType(stmt, indexBasedOne, type, dataType, dataType.armyType(), value);

        }


    }


    @Nullable
    @Override
    final Object get(final ResultSet resultSet, final int indexBasedOne, final MappingType type, final DataType dataType)
            throws SQLException {
        final Object value;

        if (!(dataType instanceof SQLType)) {
            value = resultSet.getString(indexBasedOne);
        } else if (!(dataType instanceof PgType)) {
            throw mapMethodError(type, dataType);
        } else if (dataType.isArray()) {
            value = resultSet.getString(indexBasedOne);
        } else switch ((PgType) dataType) {
            case BOOLEAN:
                value = resultSet.getObject(indexBasedOne, Boolean.class);
                break;
            case SMALLINT:
                value = resultSet.getObject(indexBasedOne, Short.class);
                break;
            case INTEGER:
                value = resultSet.getObject(indexBasedOne, Integer.class);
                break;
            case BIGINT:
                value = resultSet.getObject(indexBasedOne, Long.class);
                break;
            case DECIMAL:
                value = resultSet.getObject(indexBasedOne, BigDecimal.class);
                break;
            case DOUBLE:
                value = resultSet.getObject(indexBasedOne, Double.class);
                break;
            case REAL:
                value = resultSet.getObject(indexBasedOne, Float.class);
                break;
            case BYTEA: { // postgre client protocol body must less than 2^32 byte
                if (type instanceof MappingType.SqlString) {
                    value = resultSet.getString(indexBasedOne);
                } else {
                    value = resultSet.getBytes(indexBasedOne);
                }
            }
            break;
            case TIME: {
                if (type instanceof MappingType.SqlOffsetTime) {
                    value = resultSet.getObject(indexBasedOne, OffsetTime.class);
                } else {
                    value = resultSet.getObject(indexBasedOne, LocalTime.class);
                }
            }
            break;
            case DATE:
                value = resultSet.getObject(indexBasedOne, LocalDate.class);
                break;
            case TIMETZ:
                value = resultSet.getObject(indexBasedOne, OffsetTime.class);
                break;
            case TIMESTAMP: {
                if (type instanceof MappingType.SqlOffsetDateTime) {
                    value = resultSet.getObject(indexBasedOne, OffsetDateTime.class);
                } else {
                    value = resultSet.getObject(indexBasedOne, LocalDateTime.class);
                }
            }
            break;
            case TIMESTAMPTZ:
                value = resultSet.getObject(indexBasedOne, OffsetDateTime.class);
                break;
            case UUID:
                if (type instanceof MappingType.SqlString) {
                    value = resultSet.getString(indexBasedOne);
                } else {
                    value = resultSet.getObject(indexBasedOne, UUID.class);
                }
                break;
            case PG_LSN: {
                final long v;
                v = resultSet.getLong(indexBasedOne);
                if (v != 0 || resultSet.getObject(indexBasedOne) != null) {
                    value = v;
                } else {
                    value = null;
                }
            }
            break;
            default:
                value = resultSet.getString(indexBasedOne);

        }
        return value;
    }


    /// @see <a href="https://www.postgresql.org/docs/current/runtime-config-client.html#GUC-DEFAULT-TRANSACTION-ISOLATION">default_transaction_isolation</a>
    final Isolation readIsolation(final String level) {
        final Isolation isolation;
        switch (level.toUpperCase(Locale.ROOT)) {
            case "READ COMMITTED":
                isolation = Isolation.READ_COMMITTED;
                break;
            case "REPEATABLE READ":
                isolation = Isolation.REPEATABLE_READ;
                break;
            case "SERIALIZABLE":
                isolation = Isolation.SERIALIZABLE;
                break;
            case "READ UNCOMMITTED":
                isolation = Isolation.READ_UNCOMMITTED;
                break;
            default:
                throw unknownIsolation(level);

        }
        return isolation;
    }

    final void handleAutoCommitAfterTransactionEndForPostgreFetchSize() {
        try {
            if (!this.conn.getAutoCommit()) {
                // see postgre jdbc fetch size
                // see io.army.jdbc.JdbcExecutor.bindStatementOption()
                this.conn.setAutoCommit(true);
            }
        } catch (Exception e) {
            throw handleException(e);
        }
    }

    @Override
    final String parseCursorFetch(final String safeCursorName, Direction direction, @Nullable Long rowCount) {
        final StringBuilder builder = new StringBuilder(45);
        builder.append("FETCH")
                .append(_Constant.SPACE);

        appendCursorDirection(builder, direction, rowCount);

        return builder.append(_Constant.SPACE_FROM)
                .append(_Constant.SPACE)
                .append(safeCursorName)
                .toString();
    }

    @Override
    final String parseCursorMove(final String safeCursorName, Direction direction, @Nullable Long rowCount) {
        final StringBuilder builder = new StringBuilder(45);
        builder.append("MOVE")
                .append(_Constant.SPACE);

        appendCursorDirection(builder, direction, rowCount);

        return builder.append(_Constant.SPACE_FROM)
                .append(_Constant.SPACE)
                .append(safeCursorName)
                .toString();
    }

    @Override
    final String parseCursorClose(final String safeCursorName) {
        return _StringUtils.builder(6 + safeCursorName.length())
                .append("CLOSE")
                .append(_Constant.SPACE)
                .append(safeCursorName)
                .toString();
    }




    /*-------------------below private static  -------------------*/

    /// @see #bind(PreparedStatement, int, MappingType, DataType, Object)
    private PGobject createPgObject(final MappingType type, final DataType dataType, final Object value) throws SQLException {
        final String v;
        if (value instanceof String) {
            v = (String) value;
        } else if (value instanceof Reader) {
            try (Reader reader = (Reader) value) {
                final char[] buffer = new char[2048];
                final StringBuilder builder = new StringBuilder();
                for (int length; (length = reader.read(buffer)) > 0; ) {
                    builder.append(buffer, 0, length);
                }
                v = builder.toString();
            } catch (Exception e) {
                throw handleException(e);
            }
        } else if (value instanceof Path) {
            try {
                v = Files.readString((Path) value);
            } catch (Exception e) {
                throw handleException(e);
            }
        } else {
            throw beforeBindMethodError(type, dataType, value);
        }
        final PGobject pgObject = new PGobject();
        pgObject.setType(dataType.safeTypeAlias().toLowerCase(Locale.ROOT));
        pgObject.setValue(v);

        return pgObject;
    }

    private static void appendCursorDirection(final StringBuilder builder, Direction direction, @Nullable Long rowCount) {
        switch (direction) {
            case NEXT:
                builder.append("NEXT");
                break;
            case PRIOR:
                builder.append("PRIOR");
                break;
            case FIRST:
                builder.append("FIRST");
                break;
            case LAST:
                builder.append("LAST");
                break;
            case FORWARD: {
                builder.append("FORWARD");
                if (rowCount != null) {
                    builder.append(_Constant.SPACE)
                            .append(rowCount);
                }
            }
            break;
            case BACKWARD: {
                builder.append("BACKWARD");
                if (rowCount != null) {
                    builder.append(_Constant.SPACE)
                            .append(rowCount);
                }
            }
            break;
            case RELATIVE: {
                if (rowCount == null) {
                    // no bug,never here
                    throw new IllegalArgumentException();
                }
                builder.append("RELATIVE ")
                        .append(rowCount);
            }
            break;
            case ABSOLUTE: {
                if (rowCount == null) {
                    // no bug,never here
                    throw new IllegalArgumentException();
                }
                builder.append("ABSOLUTE ")
                        .append(rowCount);
            }
            break;
            case FORWARD_ALL:
                builder.append("FORWARD ALL");
                break;
            case BACKWARD_ALL:
                builder.append("BACKWARD ALL");
                break;
            default:
                throw _Exceptions.unexpectedEnum(direction);

        }
    }


    /// @see #sessionTransactionCharacteristics(Function, Function)
    private static boolean readBooleanFromMultiResult(Statement statement) throws SQLException {
        if (!statement.getMoreResults()) {
            statement.getMoreResults(Statement.CLOSE_ALL_RESULTS);
            throw driverError();
        }

        try (ResultSet resultSet = statement.getResultSet()) {
            if (!resultSet.next()) {
                throw driverError();
            }
            return resultSet.getBoolean(1);
        }
    }


    @Nullable
    private static Boolean appendDeferrable(final TransactionOption option, final StringBuilder builder) {
        final Boolean deferrable;
        deferrable = option.valueOf(DEFERRABLE);
        if (deferrable != null) {
            builder.append(_Constant.SPACE_COMMA_SPACE);
            if (!deferrable) {
                builder.append("NOT")
                        .append(_Constant.SPACE);
            }
            builder.append("DEFERRABLE");
        }
        return deferrable;
    }


    private static final class LocalExecutor extends PostgreExecutor implements SyncLocalExecutor {

        private TransactionInfo transactionInfo;

        private LocalExecutor(JdbcExecutorFactory factory, Connection conn, String sessionName) {
            super(factory, conn, sessionName);
        }

        /// @see <a href="https://www.postgresql.org/docs/current/sql-start-transaction.html">START TRANSACTION Statement</a>
        /// @see <a href="https://www.postgresql.org/docs/current/runtime-config-client.html#GUC-DEFAULT-TRANSACTION-ISOLATION">default_transaction_isolation</a>
        @Override
        public TransactionInfo startTransaction(final TransactionOption option, final HandleMode mode, Function<Option<?>, ?> sessionFunc) {
            final StringBuilder builder = new StringBuilder(168);

            int stmtCount = 0;
            if (this.transactionInfo != null) {
                handleInTransaction(builder, mode);
                stmtCount++;
            }

            final Isolation isolation;
            isolation = option.isolation();

            if (isolation == null) {
                builder.append("SHOW")
                        .append(_Constant.SPACE)
                        .append("default_transaction_isolation")
                        .append(_Constant.SEMICOLON);
                stmtCount++;
            }

            builder.append(START_TRANSACTION_SPACE);
            final boolean readOnly = option.isReadOnly();
            if (readOnly) {
                builder.append(READ_ONLY);
            } else {
                builder.append(READ_WRITE);
            }

            if (isolation != null) {
                builder.append(_Constant.SPACE_COMMA_SPACE)
                        .append(ISOLATION_LEVEL_SPACE);
                standardIsolation(isolation, builder);
            }

            final Boolean deferrable;
            deferrable = appendDeferrable(option, builder);
            stmtCount++;

            // execute start transaction statements
            final Isolation finalIsolation;
            finalIsolation = executeStartTransaction(stmtCount, isolation, builder.toString());

            final TransactionInfo.InfoBuilder infoBuilder;
            infoBuilder = TransactionInfo.builder(true, finalIsolation, readOnly);
            infoBuilder.option(option);
            if (deferrable != null) {
                infoBuilder.option(DEFERRABLE, deferrable);
            }

            final TransactionInfo info;
            this.transactionInfo = info = infoBuilder.build();
            return info;
        }


        @Nullable
        @Override
        public TransactionInfo commit(Function<Option<?>, ?> optionFunc, Function<Option<?>, ?> sessionFunc) {
            return commitOrRollback(true, optionFunc);
        }

        @Nullable
        @Override
        public TransactionInfo rollback(Function<Option<?>, ?> optionFunc, Function<Option<?>, ?> sessionFunc) {
            return commitOrRollback(false, optionFunc);
        }

        @Nullable
        @Override
        TransactionInfo obtainTransaction() {
            return this.transactionInfo;
        }


        /// @see <a href="https://www.postgresql.org/docs/current/sql-commit.html">COMMIT Statement</a>
        /// @see <a href="https://www.postgresql.org/docs/current/sql-rollback.html">ROLLBACK Statement</a>
        @Nullable
        private TransactionInfo commitOrRollback(final boolean commit, final Function<Option<?>, ?> optionFunc)
                throws DataAccessException {

            final StringBuilder builder = new StringBuilder(20);
            if (commit) {
                builder.append(COMMIT);
            } else {
                builder.append(ROLLBACK);
            }

            final boolean chain;
            chain = transactionChain(optionFunc, builder);

            final TransactionInfo currentInfo = this.transactionInfo;
            if (chain && currentInfo == null) {
                throw notInTransactionAndChainConflict();
            }

            executeSimpleStaticStatement(builder.toString(), LOG);

            if (this.factory.postgreFetchSizeAutoCommit) {
                handleAutoCommitAfterTransactionEndForPostgreFetchSize(); // handle for fetch size
            }

            final TransactionInfo newInfo;
            if (chain) {
                newInfo = TransactionInfo.forChain(currentInfo);
            } else {
                newInfo = null;
            }
            this.transactionInfo = newInfo;
            return newInfo;
        }


    } // LocalExecutor


    private static class RmExecutor extends PostgreExecutor implements SyncRmExecutor {


        private TransactionInfo transactionInfo;

        private RmExecutor(JdbcExecutorFactory factory, Connection conn, String sessionName) {
            super(factory, conn, sessionName);
        }

        /// @see <a href="https://www.postgresql.org/docs/current/sql-start-transaction.html">START TRANSACTION Statement</a>
        /// @see <a href="https://www.postgresql.org/docs/current/runtime-config-client.html#GUC-DEFAULT-TRANSACTION-ISOLATION">default_transaction_isolation</a>
        @Override
        public final TransactionInfo start(final Xid xid, final int flags, TransactionOption option, Function<Option<?>, ?> sessionFunc)
                throws RmException {

            final TransactionInfo info;
            info = this.transactionInfo;

            final TransactionInfo resultInfo;
            if (flags == RmSession.TM_NO_FLAGS) {
                if (info != null) {
                    throw _Exceptions.xaBusyOnOtherTransaction(this, xid);
                }
                resultInfo = startLocalTransaction(xid, flags, option);

            } else if (flags == RmSession.TM_JOIN) {
                if (info == null) {
                    throw _Exceptions.xaNotFoundBranch(this, xid, "join");
                }

                final int targetFlags = info.nonNullOf(Option.XA_FLAGS);
                final XaStates states = info.nonNullOf(Option.XA_STATES);

                if ((targetFlags & RmSpec.TM_FAIL) != 0) {
                    throw _Exceptions.xaTransactionRollbackOnly(this, xid);
                } else if ((targetFlags & RmSpec.TM_SUCCESS) == 0) {
                    throw _Exceptions.xaNotFoundBranch(this, xid, "join");
                } else if (states != XaStates.IDLE) {
                    throw _Exceptions.xaNotFoundBranch(this, xid, "join");
                }

                resultInfo = TransactionInfo.forXaStartJoin(info);

            } else {
                throw _Exceptions.xaInvalidFlag(this, flags, "start");
            }

            if (this.transactionInfo != info) {
                throw _Exceptions.concurrentModification(this);
            }

            this.transactionInfo = resultInfo;
            return resultInfo;
        }

        @Override
        public final TransactionInfo end(final Xid xid, final int flags, Function<Option<?>, ?> optionFunc, Function<Option<?>, ?> sessionFunc)
                throws RmException {

            if (flags != RmSession.TM_SUCCESS && flags != RmSession.TM_FAIL) {
                throw _Exceptions.xaInvalidFlag(this, flags, "end");
            }

            final TransactionInfo info;
            info = this.transactionInfo;

            if (info == null) {
                throw _Exceptions.xaNonCurrentTransaction(this, xid);
            } else if (!xid.equals(info.nonNullOf(Option.XID))) {
                throw _Exceptions.xaNonCurrentTransaction(this, xid);
            }

            final XaStates states;
            states = info.nonNullOf(Option.XA_STATES);
            final int targetFlags = info.nonNullOf(Option.XA_FLAGS);

            if (states != XaStates.ACTIVE) {
                throw _Exceptions.xaTransactionDontSupportEndCommand(this, xid, states);
            } else if ((targetFlags & RmSession.TM_SUSPEND) != 0) {
                throw _Exceptions.xaTransactionDontSupportEndCommand(this, xid, states);
            }

            final TransactionInfo newInfo;
            newInfo = TransactionInfo.forXaEnd(flags, info);

            if (this.transactionInfo != info) {
                throw _Exceptions.concurrentModification(this);
            }
            this.transactionInfo = newInfo;
            return newInfo;
        }


        /// @see <a href="https://www.postgresql.org/docs/current/sql-prepare-transaction.html">PREPARE TRANSACTION</a>
        @Override
        public final int prepare(final Xid xid, Function<Option<?>, ?> optionFunc, Function<Option<?>, ?> sessionFunc)
                throws RmException {

            final TransactionInfo info;
            info = this.transactionInfo;

            if (info == null) {
                throw _Exceptions.xaNonCurrentTransaction(this, xid);
            }

            final Xid targetXid = info.nonNullOf(Option.XID);
            if (!xid.equals(targetXid)) {
                throw _Exceptions.xaNonCurrentTransaction(this, xid);
            }

            final XaStates states;
            final int targetFlags;

            states = info.nonNullOf(Option.XA_STATES);
            targetFlags = info.nonNullOf(Option.XA_FLAGS);

            if (states != XaStates.IDLE) {
                throw _Exceptions.xaStatesDontSupportPrepareCommand(this, targetXid, states);
            } else if ((targetFlags & RmSession.TM_SUCCESS) == 0) {
                throw _Exceptions.xaStatesDontSupportPrepareCommand(this, targetXid, states);
            } else if ((targetFlags & RmSession.TM_SUSPEND) != 0) {
                throw _Exceptions.xaStatesDontSupportPrepareCommand(this, targetXid, states);
            } else if ((targetFlags & RmSession.TM_FAIL) != 0) {
                throw _Exceptions.xaTransactionRollbackOnly(this, targetXid);
            }

            final StringBuilder builder = new StringBuilder(140);

            final boolean readOnly;
            readOnly = info.isReadOnly();
            if (readOnly) {
                builder.append("COMMIT");
            } else {
                builder.append("PREPARE TRANSACTION");
                xidToString(targetXid, builder);
            }

            executeRmStatement(builder.toString(), LOG, RmOperation.PREPARE, this::mapXaCode);

            if (this.factory.postgreFetchSizeAutoCommit) {
                handleAutoCommitAfterTransactionEndForPostgreFetchSize(); // handle for fetch size
            }
            if (this.transactionInfo != info) {
                throw _Exceptions.concurrentModification(this);
            }
            this.transactionInfo = null; // clear current transaction info
            return readOnly ? RmSession.XA_RDONLY : RmSession.XA_OK;
        }


        /// @see <a href="https://www.postgresql.org/docs/current/sql-commit-prepared.html">COMMIT PREPARED</a>
        /// @see <a href="https://www.postgresql.org/docs/current/sql-commit.html">COMMIT</a>
        @Override
        public final void commit(final Xid xid, final int flags, Function<Option<?>, ?> optionFunc, Function<Option<?>, ?> sessionFunc)
                throws RmException {

            RmUtils.notNullXid(this, xid);
            RmUtils.validateCommitFlag(this, flags);

            final StringBuilder builder = new StringBuilder(140);

            final TransactionInfo info = this.transactionInfo;
            final Xid targetXid;
            final int targetFlags;
            final XaStates states;

            if ((flags & RmSession.TM_ONE_PHASE) == 0) { // two phase commit
                if (info != null && xid.equals(info.nonNullOf(Option.XID))) {
                    throw _Exceptions.xaStatesDontSupportCommitCommand(this, xid, info.nonNullOf(Option.XA_STATES));
                }
                builder.append("COMMIT PREPARED");
                xidToString(xid, builder);
            } else if ((targetXid = info.valueOf(Option.XID)) == null || !targetXid.equals(xid)) {
                throw _Exceptions.xaNonCurrentTransaction(this, xid); // here use xid
            } else if ((states = info.nonNullOf(Option.XA_STATES)) != XaStates.IDLE) {
                throw _Exceptions.xaStatesDontSupportCommitCommand(this, targetXid, states);
            } else if (((targetFlags = info.nonNullOf(Option.XA_FLAGS)) & RmSession.TM_SUCCESS) == 0) {
                throw _Exceptions.xaStatesDontSupportCommitCommand(this, targetXid, states);
            } else if ((targetFlags & RmSession.TM_FAIL) != 0) {
                throw _Exceptions.xaTransactionRollbackOnly(this, targetXid);
            } else {
                builder.append(COMMIT);
            }

            executeRmStatement(builder.toString(), LOG, RmOperation.COMMIT, this::mapXaCode);

            if ((flags & RmSession.TM_ONE_PHASE) == 0) { // two phase commit
                return;
            }

            if (this.transactionInfo != info) {
                throw _Exceptions.concurrentModification(this);
            }

            this.transactionInfo = null; // clear for one phase
            if (this.factory.postgreFetchSizeAutoCommit) {
                handleAutoCommitAfterTransactionEndForPostgreFetchSize(); // handle for fetch size
            }
        }


        /// @see <a href="https://www.postgresql.org/docs/current/sql-rollback-prepared.html">ROLLBACK PREPARED</a>
        /// @see <a href="https://www.postgresql.org/docs/current/sql-rollback.html">ROLLBACK</a>
        @Override
        public final void rollback(final Xid xid, Function<Option<?>, ?> optionFunc, Function<Option<?>, ?> sessionFunc) throws RmException {

            final TransactionInfo info;
            info = this.transactionInfo;

            final StringBuilder builder = new StringBuilder(140);

            final Xid infoXid;
            final boolean onePhaseRollback;
            if (info != null && (infoXid = info.nonNullOf(Option.XID)).equals(xid)) {
                // rollback current transaction
                if (info.nonNullOf(Option.XA_STATES) != XaStates.IDLE) {
                    throw _Exceptions.xaStatesDontSupportRollbackCommand(infoXid, info.nonNullOf(Option.XA_STATES));
                }
                if (info.nonNullOf(Option.XA_FLAGS) != RmSession.TM_SUCCESS
                        && info.nonNullOf(Option.XA_FLAGS) != RmSession.TM_FAIL) {
                    throw _Exceptions.xaStatesDontSupportRollbackCommand(infoXid, info.nonNullOf(Option.XA_STATES));
                }
                onePhaseRollback = true;
                builder.append(ROLLBACK);
            } else {
                onePhaseRollback = false;
                builder.append("ROLLBACK PREPARED");
                xidToString(xid, builder);
            }

            executeSimpleStaticStatement(builder.toString(), LOG, XA_ERROR_CODE_MAP::get);

            if (onePhaseRollback) {
                this.transactionInfo = null; // clear for one phase
                if (this.factory.postgreFetchSizeAutoCommit) {
                    handleAutoCommitAfterTransactionEndForPostgreFetchSize(); // handle for fetch size
                }

            }

        }

        @Override
        public final void forget(Xid xid, Function<Option<?>, ?> optionFunc, Function<Option<?>, ?> sessionFunc) throws RmException {
            throw _Exceptions.xaDontSupportForget(Database.PostgreSQL);
        }

        @Override
        public final Stream<Xid> recover(int flags, Function<Option<?>, ?> optionFunc, StreamOption option, Function<Option<?>, ?> sessionFunc)
                throws RmException {

            final Stream<Xid> stream;
            if (flags == RmSession.TM_END_RSCAN) {
                final String sql = "SELECT gid FROM pg_prepared_xacts where database = current_database()";
                stream = jdbcRecover(sql, this::recordToXid, option, sessionFunc);
            } else if (flags == RmSession.TM_START_RSCAN) {
                stream = Stream.empty();
            } else {
                throw _Exceptions.xaInvalidFlag(flags, "recover");
            }
            return stream;
        }


        @Override
        public final boolean isSupportForget() {
            // always false , postgre don't support forget
            return false;
        }

        @Override
        public final int startSupportFlags() {
            return RmSession.TM_JOIN;
        }

        @Override
        public final int endSupportFlags() {
            return RmSession.TM_SUCCESS
                    | RmSession.TM_FAIL;
        }

        @Override
        public final int commitSupportFlags() {
            return RmSession.TM_ONE_PHASE;
        }

        @Override
        public final int recoverSupportFlags() {
            return RmSession.TM_START_RSCAN
                    | RmSession.TM_END_RSCAN;
        }

        @Override
        public final boolean isSameRm(final RmSpec s) throws SessionException {
            try {
                return s instanceof XaConnRmExecutor
                        && this instanceof XaConnRmExecutor
                        && ((XaConnRmExecutor) this).xaConn.getXAResource().isSameRM(((XaConnRmExecutor) s).xaConn.getXAResource());
            } catch (Exception e) {
                throw handleRmException(e);
            }
        }

        @Nullable
        @Override
        final TransactionInfo obtainTransaction() {
            return this.transactionInfo;
        }


        private TransactionInfo startLocalTransaction(final Xid xid, final int flags, TransactionOption option) {

            final StringBuilder builder = new StringBuilder(140);

            final Isolation isolation;
            isolation = option.isolation();
            int stmtCount = 0;
            if (isolation == null) {
                builder.append("SHOW default_transaction_isolation ; ");
                stmtCount++;
            }

            builder.append("START TRANSACTION ");
            final boolean readOnly = option.isReadOnly();
            if (readOnly) {
                builder.append(READ_ONLY);
            } else {
                builder.append(READ_WRITE);
            }

            if (isolation != null) {
                builder.append(_Constant.SPACE_COMMA_SPACE)
                        .append(this.mappingHandler.isolationToName(isolation));
            }

            final Boolean deferrable;
            deferrable = appendDeferrable(option, builder);
            stmtCount++;

            // execute start transaction statements
            final Isolation finalIsolation;
            finalIsolation = executeStartTransaction(stmtCount, isolation, builder.toString(), XA_ERROR_CODE_MAP::get);

            final TransactionInfo.InfoBuilder infoBuilder;
            infoBuilder = TransactionInfo.builder(true, finalIsolation, readOnly);
            infoBuilder.option(xid, flags, XaStates.ACTIVE, option);

            if (deferrable != null) {
                infoBuilder.option(DEFERRABLE, deferrable);
            }

            return infoBuilder.build();
        }

        private void xidToString(final Xid xid, final StringBuilder builder) {
            final String gtrid, bqual;
            gtrid = xid.getGtrid();
            bqual = xid.getBqual();


            final byte[] gtridBytes, bqualBytes;

            if (!_StringUtils.hasText(gtrid)) {
                throw _Exceptions.xaGtridNoText();
            } else if ((gtridBytes = gtrid.getBytes(StandardCharsets.UTF_8)).length > 64) {
                throw _Exceptions.xaGtridBeyond64Bytes();
            }

            if (!_StringUtils.hasText(bqual)) {
                throw _Exceptions.xaBqualNonNullAndNoText();
            } else if ((bqualBytes = bqual.getBytes(StandardCharsets.UTF_8)).length > 64) {
                throw _Exceptions.xaBqualBeyond64Bytes();
            }

            final Base64.Encoder encoder = Base64.getEncoder();

            builder.append(_Constant.SPACE)
                    .append(_Constant.QUOTE)
                    .append(xid.getFormatId())
                    .append('_')
                    .append(encoder.encodeToString(gtridBytes))
                    .append('_')
                    .append(encoder.encodeToString(bqualBytes))
                    .append(_Constant.QUOTE);

        }


        @Nullable
        private Xid recordToXid(final DataRecord row) {

            final String xidStr;
            xidStr = row.getNonNull(0, String.class);

            Xid xid;
            try {
                final int leftHyphen, rightHyphen;
                leftHyphen = xidStr.indexOf('_');
                rightHyphen = xidStr.indexOf('_', leftHyphen + 1);

                final int formatId;
                formatId = Integer.parseInt(xidStr.substring(0, leftHyphen));

                final Base64.Decoder decoder = Base64.getMimeDecoder();
                final byte[] gtridBytes, bqualBytes;

                gtridBytes = decoder.decode(xidStr.substring(leftHyphen + 1, rightHyphen));
                bqualBytes = decoder.decode(xidStr.substring(rightHyphen + 1));

                final String gtrid, bqual;
                gtrid = new String(gtridBytes, StandardCharsets.UTF_8);
                if (bqualBytes.length == 0) {
                    bqual = null;
                } else {
                    bqual = new String(bqualBytes, StandardCharsets.UTF_8);
                }

                xid = Xid.from(gtrid, bqual, formatId);
            } catch (Exception e) {
                xid = null;
            }

            return xid;
        }


        /// @see #prepare(Xid, Function, Function)
        private int mapXaCode(RmOperation operation, SQLException e) {
            final int xaCode;
            switch (operation) {
                case PREPARE: {
                    if (isPostgreSQLIntegrityConstraintViolation(e)) {
                        xaCode = RmException.XA_RBINTEGRITY;
                    } else {
                        xaCode = RmException.XAER_RMFAIL;
                    }
                }
                break;
                case COMMIT:
                case ROLLBACK:
                default:
                    xaCode = RmException.XAER_RMERR;
            }
            return xaCode;
        }

        private static boolean isPostgreSQLIntegrityConstraintViolation(SQLException sqlException) {
            if (!(sqlException instanceof PSQLException)) {
                return false;
            }
            String sqlState = sqlException.getSQLState();
            return sqlState != null
                    && sqlState.length() == 5
                    && sqlState.startsWith("23"); // Class 23 - Integrity Constraint Violation
        }


    } // RmExecutor

    private static final class XaConnRmExecutor extends RmExecutor implements XaConnectionExecutor {

        private final XAConnection xaConn;

        private XaConnRmExecutor(JdbcExecutorFactory factory, XAConnection xaConn, Connection conn, String sessionName) {
            super(factory, conn, sessionName);
            this.xaConn = xaConn;
        }

        @Override
        public XAConnection getXAConnection() {
            return this.xaConn;
        }

        @Override
        public void closeXaConnection() throws SQLException {
            this.xaConn.close();
        }

    } // XaConnRmExecutor


}
