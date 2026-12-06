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

import io.army.ArmyException;
import io.army.codec.JsonCodec;
import io.army.codec.XmlCodec;
import io.army.criteria.*;
import io.army.criteria.impl.inner._Insert;
import io.army.criteria.impl.inner._MultiDml;
import io.army.criteria.impl.inner._SingleDml;
import io.army.criteria.impl.inner._Statement;
import io.army.dialect.Database;
import io.army.env.ArmyKey;
import io.army.env.SqlLogMode;
import io.army.executor.DataAccessException;
import io.army.executor.ExecutorSupport;
import io.army.lang.Nullable;
import io.army.mapping.MappingType;
import io.army.meta.ChildTableMeta;
import io.army.meta.PrimaryFieldMeta;
import io.army.meta.TableMeta;
import io.army.option.Option;
import io.army.pojo.ObjectAccessor;
import io.army.pojo.ObjectAccessorFactory;
import io.army.result.ChildDmlNoTractionException;
import io.army.result.ChildUpdateException;
import io.army.result.CurrentRecord;
import io.army.result.ResultStates;
import io.army.stmt.GeneratedKeyStmt;
import io.army.stmt.SingleSqlStmt;
import io.army.stmt.Stmt;
import io.army.stmt.TwoStmtQueryStmt;
import io.army.transaction.*;
import io.army.type.ImmutableSpec;
import io.army.util.*;
import org.slf4j.Logger;

import java.util.*;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/// This class is all implementation of {@link Session}.
/// This class is direct base class of following :
///
/// - {@code  io.army.sync.ArmySyncSession}
/// - {@code io.army.reactive.ArmyReactiveSession}
///
/// Package class
///
/// @since 0.6.0
abstract class ArmySession<F extends ArmySessionFactory> implements PackageSession {

    protected static final Consumer<ResultStates> OPTIMISTIC_LOCK_VALIDATOR = ArmySession::validateOptimisticLock;


    final F factory;

    final String name;

    final boolean readonly;

    final boolean allowQueryInsert;

    private final Visible visible;

    /// Package constructor
    ArmySession(ArmySessionFactory.ArmySessionBuilder<F, ?, ?> builder) {

        this.name = builder.name;
        this.readonly = builder.readonly;
        this.visible = builder.visible;
        this.allowQueryInsert = builder.allowQueryInsert;

        assert _StringUtils.hasText(this.name);
        assert this.visible != null;
        this.factory = builder.factory;
    }


    @Override
    public final String name() {
        return this.name;
    }

    @Override
    public final boolean isReadonlySession() {
        return this.readonly;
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
        } else if ((info = obtainTransactionInfo()) == null) {
            readOnlyStatus = false;
        } else {
            readOnlyStatus = info.inTransaction() && info.isReadOnly();
        }
        return readOnlyStatus;
    }

    @Override
    public final boolean hasTransactionInfo() {
        return obtainTransactionInfo() != null;
    }

    @Override
    public final Visible visible() {
        return this.visible;
    }

    @Override
    public final boolean isQueryInsertAllowed() {
        return this.allowQueryInsert;
    }

    @Override
    public final Database serverDatabase() {
        return this.factory.serverDatabase;
    }

    @Override
    public final Database dialectDatabase() {
        return this.factory.dialectDatabase;
    }

    @Override
    public final <T> TableMeta<T> tableMeta(Class<T> domainClass) {
        final TableMeta<T> table;
        table = this.factory.getTable(domainClass);
        if (table == null) {
            String m = String.format("Not found %s for %s.", TableMeta.class.getName(), domainClass.getName());
            throw new IllegalArgumentException(m);
        }
        return table;
    }

    @Nullable
    @Override
    public final Object getAttribute(Object key) {
        final Map<Object, Object> map;
        map = obtainAttributeMap();
        if (map == null) {
            return null;
        }
        return map.get(key);
    }

    @Override
    public final void setAttribute(Object key, Object value) {
        obtainOrCreateAttributeMap().put(key, value);
    }

    @Override
    public final Set<Object> getAttributeKeys() {
        final Map<Object, Object> map;
        map = obtainAttributeMap();
        if (map == null) {
            return Collections.emptySet();
        }
        return Collections.unmodifiableSet(map.keySet());
    }

    @Nullable
    @Override
    public final Object removeAttribute(final Object key) {
        final Map<Object, Object> map;
        map = obtainAttributeMap();
        if (map == null) {
            return null;
        }
        return map.remove(key);
    }

    @Override
    public final int attributeSize() {
        final Map<Object, Object> map;
        map = obtainAttributeMap();
        return map == null ? 0 : map.size();
    }

    @Override
    public final Set<Map.Entry<Object, Object>> attributeEntrySet() {
        final Map<Object, Object> map;
        map = obtainAttributeMap();
        if (map == null) {
            return Collections.emptySet();
        }
        return Collections.unmodifiableSet(map.entrySet());
    }

    @Override
    public final JsonCodec jsonCodec() {
        return this.factory.jsonCodec();
    }

    @Override
    public final XmlCodec xmlCodec() {
        return this.factory.xmlCodec();
    }

    @Override
    public final <T> T nonNullOf(Option<T> option) {
        return PackageSession.super.nonNullOf(option);
    }

    @Override
    public final int hashCode() {
        return super.hashCode();
    }

    @Override
    public final boolean equals(Object obj) {
        return obj == this;
    }


    @Override
    public final String toString() {
        return _StringUtils.builder(86)
                .append(getClass().getName())
                .append("[name:")
                .append(this.name)
                .append(",hash:")
                .append(System.identityHashCode(this))
                .append(",factoryName:")
                .append(this.factory.name)
                .append(']')
                .toString();
    }

    /*-------------------below protected template methods -------------------*/

    protected abstract Logger getLogger();

    @Nullable
    protected abstract TransactionInfo obtainTransactionInfo();


    protected abstract void rollbackOnlyOnError(ChildUpdateException cause);


    @Nullable
    protected abstract Map<Object, Object> obtainAttributeMap();


    protected abstract Map<Object, Object> obtainOrCreateAttributeMap();

    protected final boolean isMultiTableDomainDml(final DmlStatement statement) {
        return this.factory.serverDatabase == Database.MySQL
                && statement instanceof _SingleDml._DomainDml
                && ((_SingleDml._DomainDml) statement).isChildDml();
    }


    protected final Stmt parseDqlStatement(final DqlStatement statement, final StmtOption option) {

        final SqlLogMode logMode;
        logMode = obtainSqlLogMode();

        final long startNanoSecond;
        if (logMode != SqlLogMode.OFF && this.factory.sqlParsingCostTime) {
            startNanoSecond = System.nanoTime();
        } else {
            startNanoSecond = -1L;
        }

        final Stmt stmt;
        if (statement instanceof SelectStatement) {
            stmt = this.factory.dialectParser.select((SelectStatement) statement, option.isParseBatchAsMultiStmt(), this);
        } else if (statement instanceof Values) {
            stmt = this.factory.dialectParser.values((Values) statement, this);
        } else if (!(statement instanceof DmlStatement)) {
            stmt = this.factory.dialectParser.dialectDql(statement, this);
        } else if (statement instanceof InsertStatement) {
            stmt = this.factory.dialectParser.insert((InsertStatement) statement, this);
        } else if (statement instanceof _Statement._ChildStatement) {
            throw new ArmyException("current api don't support child dml statement.");
        } else if (statement instanceof UpdateStatement) {
            stmt = this.factory.dialectParser.update((UpdateStatement) statement, option.isParseBatchAsMultiStmt(), this);
        } else if (statement instanceof DeleteStatement) {
            stmt = this.factory.dialectParser.delete((DeleteStatement) statement, option.isParseBatchAsMultiStmt(), this);
        } else {
            stmt = this.factory.dialectParser.dialectDml((DmlStatement) statement, this);
        }

        if (logMode != SqlLogMode.OFF) {
            printSql(logMode, stmt, startNanoSecond);
        }
        return stmt;
    }


    protected final Stmt parseInsertStatement(final InsertStatement statement) {
        final SqlLogMode logMode;
        logMode = obtainSqlLogMode();

        final long startNanoSecond;
        if (logMode != SqlLogMode.OFF && this.factory.sqlParsingCostTime) {
            startNanoSecond = System.nanoTime();
        } else {
            startNanoSecond = -1L;
        }

        final Stmt stmt;
        stmt = this.factory.dialectParser.insert(statement, this);
        if (logMode != SqlLogMode.OFF) {
            printSql(logMode, stmt, startNanoSecond);
        }
        return stmt;
    }

    protected final Stmt parseDmlStatement(final DmlStatement statement, final StmtOption option) {
        final SqlLogMode logMode;
        logMode = obtainSqlLogMode();

        final long startNanoSecond;
        if (logMode != SqlLogMode.OFF && this.factory.sqlParsingCostTime) {
            startNanoSecond = System.nanoTime();
        } else {
            startNanoSecond = -1L;
        }

        final Stmt stmt;
        if (statement instanceof UpdateStatement) {
            stmt = this.factory.dialectParser.update((UpdateStatement) statement, option.isParseBatchAsMultiStmt(), this);
        } else if (statement instanceof DeleteStatement) {
            stmt = this.factory.dialectParser.delete((DeleteStatement) statement, option.isParseBatchAsMultiStmt(), this);
        } else {
            stmt = this.factory.dialectParser.dialectDml(statement, this);
        }

        if (logMode != SqlLogMode.OFF) {
            printSql(logMode, stmt, startNanoSecond);
        }
        return stmt;
    }


    protected final void assertSession(final Statement statement) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }

        if (statement instanceof DmlStatement) {
            if (this.readonly) {
                throw _Exceptions.readOnlySession(this);
            } else if (isReadOnlyStatus()) {
                throw _Exceptions.readOnlyTransaction(this);
            } else if (statement instanceof _Statement._ChildStatement && !inTransaction()) {
                final TableMeta<?> domainTable;
                domainTable = ((_Statement._ChildStatement) statement).table();
                throw _Exceptions.childDmlNoTransaction(this, (ChildTableMeta<?>) domainTable);
            } else if (statement instanceof _Insert._QueryInsert && !this.allowQueryInsert) {
                throw _Exceptions.dontSupportSubQueryInsert(this);
            }
        }

    }


    final long getExecutionStartNanoSecond() {
        if (!this.factory.sqlExecutionCostTime) {
            return -1L;
        }
        final SqlLogMode mode;
        if (factory.sqlLogDynamic) {
            mode = factory.env.getOrDefault(ArmyKey.SQL_LOG_MODE);
        } else {
            mode = factory.sqlLogMode;
        }

        if (mode == SqlLogMode.OFF) {
            return -1L;
        }
        return System.nanoTime();
    }

    protected final SqlLogMode obtainSqlLogMode() {
        SqlLogMode mode;
        final ArmySessionFactory factory = this.factory;
        if (factory.sqlLogDynamic) {
            mode = factory.env.getOrDefault(ArmyKey.SQL_LOG_MODE);
        } else {
            mode = factory.sqlLogMode;
        }
        if (mode == SqlLogMode.OFF) {
            return mode;
        }
        final Logger logger;
        final boolean debug = mode.debug;
        logger = getLogger();
        if ((debug && !logger.isDebugEnabled()) || (!debug && !logger.isInfoEnabled())) {
            mode = SqlLogMode.OFF;
        }
        return mode;
    }

    protected final Function<Option<?>, ?> declareCursorOptionFunc() {
        final Map<Option<?>, Object> map;
        map = Collections.singletonMap(Option.ARMY_SESSION, this);
        return map::get;
    }

    /*-------------------below private methods -------------------*/


    private void printSql(final SqlLogMode mode, final Stmt stmt, final long startNanoSecond) {
        final TransactionInfo info = obtainTransactionInfo();
        final String isolation;
        final boolean readOnly;
        if (info == null) {
            isolation = null;
            readOnly = this.readonly;
        } else {
            isolation = info.isolation().name();
            readOnly = info.isReadOnly();
        }

        final StringBuilder builder = new StringBuilder(256);
        builder.append("session[name : ")
                .append(this.name)
                .append(" , hash : ")
                .append(System.identityHashCode(this))
                .append(" , isolation : ")
                .append(isolation)
                .append(" , readOnly : ")
                .append(readOnly)
                .append("]\n\n");

        this.factory.dialectParser.printStmt(stmt, mode.beautify, builder::append);

        if (startNanoSecond > -1L) {
            final long costNano, millis, micro, nano;
            costNano = System.nanoTime() - startNanoSecond;

            millis = costNano / 1000_000L;
            micro = (costNano % 1000_000L) / 1000L;
            nano = costNano % 1000L;

            builder.append("\n\nsql parsing take ")
                    .append(millis)
                    .append(" millis ")
                    .append(micro)
                    .append(" micro ")
                    .append(nano)
                    .append(" nano");
        }

        if (mode.debug) {
            getLogger().debug(builder.toString());
        } else {
            getLogger().info(builder.toString());
        }

    }


    protected final void printExecutionCostTimeLog(final Logger logger, final Stmt stmt,
                                                   final long startNanoSecond) {

        if (startNanoSecond < 1L) {
            return;
        }

        final SqlLogMode logMode;
        logMode = obtainSqlLogMode();

        final long costNano, millis, micro, nano;
        costNano = System.nanoTime() - startNanoSecond;

        millis = costNano / 1000_000L;
        micro = (costNano % 1000_000L) / 1000L;
        nano = costNano % 1000L;


        final StringBuilder builder = new StringBuilder(256);

        builder.append("session[name : ")
                .append(this.name)
                .append(" , hash : ")
                .append(System.identityHashCode(this))
                .append("]\n\n");

        this.factory.dialectParser.printStmt(stmt, logMode.beautify, builder::append);


        builder.append("\n\nsql execution take ")
                .append(millis)
                .append(" millis ")
                .append(micro)
                .append(" micro ")
                .append(nano)
                .append(" nano");

        if (logMode.debug) {
            logger.debug(builder.toString());
        } else {
            logger.info(builder.toString());
        }

    }


    /*-------------------below static method -------------------*/

    static <R> ReaderFunction<R> constructorReaderFunc(final Supplier<R> constructor) {
        return (stmt, immutableMap) -> RowFunctions.objectRowFunc(constructor, immutableMap);
    }

    static <R> ReaderFunction<R> classReaderFunc(final Class<R> resultClass) {
        return (stmt, immutableMap) -> RowFunctions.classRowFunc(resultClass, stmt);
    }

    static <R> RowFunction<R> classRowFunc(final Class<R> resultClass) {
        return stmt -> RowFunctions.classRowFunc(resultClass, stmt);
    }

    static <R> RowFunction<R> constructorRowFunc(final Supplier<R> constructor) {
        return stmt -> RowFunctions.objectRowFunc(constructor, true);
    }

    static <R> RowFunction<R> recordRowFunc(final Function<? super CurrentRecord, R> function) {
        return stmt -> function;
    }

    static void assertTransactionInfo(final @Nullable TransactionInfo info, final TransactionOption option) {
        Objects.requireNonNull(info, "info");

        _Assert.isTrue(info.inTransaction(), "info is not in transaction");

        boolean match;

        match = info.isReadOnly() == option.isReadOnly();
        _Assert.isTrue(match, "info and option readOnly is not match");

        final Isolation isolation = option.isolation();

        match = isolation == null || isolation.equals(info.isolation());
        _Assert.isTrue(match, "info and option isolation is not match");

        match = (isolation == null) == info.nonNullOf(Option.DEFAULT_ISOLATION);
        _Assert.isTrue(match, "info and option default isolation is not match");

        match = Objects.equals(info.valueOf(Option.TIMEOUT_MILLIS), option.valueOf(Option.TIMEOUT_MILLIS));
        _Assert.isTrue(match, "info and option timeout is not match");

        match = Objects.equals(info.valueOf(Option.NAME), option.valueOf(Option.NAME));
        _Assert.isTrue(match, "info and option name is not match");

        match = Objects.equals(info.valueOf(Option.LABEL), option.valueOf(Option.LABEL));
        _Assert.isTrue(match, "info and option label is not match");

    }

    static void assertXaStartTransaction(final Xid xid, final TransactionInfo info,
                                         final int flags, final TransactionOption option) {
        if (flags == RmSession.TM_NO_FLAGS) {
            assertTransactionInfo(info, option);
        }

        // must validate in transaction
        _Assert.isTrue(info.inTransaction(), "info is not in transaction");

        boolean match;

        match = xid.equals(info.valueOf(Option.XID));
        _Assert.isTrue(match, "xid not equal to info.valueOf(Option.XID)");  // fail ,executor bug

        match = info.valueOf(Option.XA_STATES) == XaStates.ACTIVE;
        _Assert.isTrue(match, "info.valueOf(Option.XA_STATES) not equal to XaStates.ACTIVE");  // fail ,executor bug

        match = info.nonNullOf(Option.XA_FLAGS) == flags;
        _Assert.isTrue(match, "info.nonNullOf(Option.XA_FLAGS) not equal to flags");  // fail ,executor bug

    }


    static void assertXaResumeTransactionInfo(final TransactionInfo info, final TransactionInfo resumeInfo) {

        int flag;

        flag = info.nonNullOf(Option.XA_FLAGS);
        _Assert.isTrue((flag & RmSpec.TM_SUSPEND) == 0, "info flags contains suspend");
        _Assert.isTrue((flag & RmSpec.TM_RESUME) == 0, "info flags contains resume");

        flag = resumeInfo.nonNullOf(Option.XA_FLAGS);
        _Assert.isTrue((flag & RmSpec.TM_SUSPEND) != 0, "resumeInfo flags not contains suspend");

        assertTransactionInfoCommon(info, resumeInfo);

    }

    static void assertXaJoinTransactionInfo(final TransactionInfo info, final TransactionInfo joinInfo) {

        int flag;

        flag = info.nonNullOf(Option.XA_FLAGS);
        _Assert.isTrue((flag & RmSpec.TM_SUCCESS) == 0, "info flags contains success");
        _Assert.isTrue((flag & RmSpec.TM_JOIN) == 0, "info flags contains join");

        flag = joinInfo.nonNullOf(Option.XA_FLAGS);
        _Assert.isTrue((flag & RmSpec.TM_SUCCESS) != 0, "joinInfo flags not contains success");

        assertTransactionInfoCommon(info, joinInfo);
    }


    private static void assertTransactionInfoCommon(TransactionInfo newInfo, TransactionInfo oldInfo) {
        boolean match;

        match = newInfo.inTransaction() == oldInfo.inTransaction();
        _Assert.isTrue(match, "newInfo and oldInfo inTransaction is not match");

        match = newInfo.isReadOnly() == oldInfo.isReadOnly();
        _Assert.isTrue(match, "newInfo and oldInfo readOnly is not match");

        match = Objects.equals(newInfo.isolation(), oldInfo.isolation());
        _Assert.isTrue(match, "newInfo and oldInfo default isolation is not match");

        match = Objects.equals(newInfo.valueOf(Option.START_MILLIS), oldInfo.valueOf(Option.START_MILLIS));
        _Assert.isTrue(match, "newInfo and oldInfo start millis is not match");

        match = Objects.equals(newInfo.valueOf(Option.TIMEOUT_MILLIS), oldInfo.valueOf(Option.TIMEOUT_MILLIS));
        _Assert.isTrue(match, "newInfo and oldInfo timeout is not match");

        match = Objects.equals(newInfo.valueOf(Option.NAME), oldInfo.valueOf(Option.NAME));
        _Assert.isTrue(match, "newInfo and oldInfo name is not match");

        match = Objects.equals(newInfo.valueOf(Option.LABEL), oldInfo.valueOf(Option.LABEL));
        _Assert.isTrue(match, "newInfo and oldInfo label is not match");


        match = Objects.equals(newInfo.valueOf(Option.XID), oldInfo.valueOf(Option.XID));  // use infoXid ; fail ,executor bug
        _Assert.isTrue(match, "newInfo and oldInfo xid is not match");

    }


    protected static void assertXaEndTransactionInfo(final TransactionInfo startInfo, int flags, final @Nullable TransactionInfo endInfo) {
        Objects.requireNonNull(endInfo, "endInfo");

        _Assert.isTrue(endInfo.inTransaction(), "endInfo is not in transaction");

        boolean match;

        match = (endInfo.nonNullOf(Option.XA_FLAGS) & flags) != 0;  // fail ,executor bug
        _Assert.isTrue(match, "endInfo flags is not match");

        if ((flags & RmSpec.TM_SUSPEND) != 0) {
            match = endInfo.valueOf(Option.XA_STATES) == XaStates.SUSPENDED;  // fail ,executor bug
            _Assert.isTrue(match, "endInfo state is not suspended");
        } else {
            match = endInfo.valueOf(Option.XA_STATES) == XaStates.IDLE;  // fail ,executor bug
            _Assert.isTrue(match, "endInfo state is not idle");
        }


        assertTransactionInfoCommon(endInfo, startInfo);

    }


    @Nullable
    protected static TableMeta<?> getBatchUpdateDomainTable(final BatchDmlStatement statement) {
        final TableMeta<?> domainTable;
        if (statement instanceof _MultiDml || statement instanceof _Statement._WithDmlSpec) {
            domainTable = null;
        } else if (statement instanceof _Statement._ChildStatement) {
            domainTable = ((_Statement._ChildStatement) statement).table();
            assert domainTable instanceof ChildTableMeta;
        } else {
            domainTable = ((_SingleDml) statement).table();
        }
        return domainTable;
    }

    static <R> Function<? super CurrentRecord, R> insertRowFunc(GeneratedKeyStmt stmt,
                                                                @Nullable Function<? super CurrentRecord, R> function) {
        final InsertQueryRowReader<R> reader = new InsertQueryRowReader<>(stmt, function);
        return reader::readOneRow;
    }

    static NullPointerException noSuchElement() {
        return new NullPointerException("No such record(row)");
    }


    protected static ChildDmlNoTractionException updateChildNoTransaction() {
        return new ChildDmlNoTractionException("insert/update/delete child must in transaction.");
    }


    protected static SessionException wrapSessionError(final Exception cause) {
        if (cause instanceof SessionException) {
            throw (SessionException) cause;
        }
        return new SessionException("unknown session error," + cause.getMessage(), cause);
    }

    public static Throwable wrapIfNeed(final Throwable cause) {
        return _Exceptions.wrapIfNeed(cause);
    }


    private static boolean isUseStaticMultiStmt(StmtOption option) {
        final boolean use;
        switch (option.multiStmtMode()) {
            case DRIVER_SPI:
                use = false;
                break;
            case DEFAULT:
            case STATIC:
            default:
                use = true;
        }
        return use;
    }

    private static void validateOptimisticLock(final ResultStates states) {
        if (states.affectedRows() > 0L) {
            return;
        }
        if (states.batchSize() > 0) {
            throw _Exceptions.batchOptimisticLock(null, states.batchNo(), states.affectedRows());
        } else {
            throw _Exceptions.optimisticLock();
        }
    }


    @FunctionalInterface
    interface ReaderFunction<R> {

        Function<? super CurrentRecord, R> apply(SingleSqlStmt stmt, boolean immutableMap);
    }


    @FunctionalInterface
    interface RowFunction<R> {

        Function<? super CurrentRecord, R> apply(SingleSqlStmt stmt);
    }


    private static final class InsertQueryRowReader<R> {

        private final GeneratedKeyStmt stmt;

        private final Function<? super CurrentRecord, R> function;

        private final PrimaryFieldMeta<?> idField;

        private final MappingType idType;

        private final int rowSize;

        private final int idSelectionIndex;

        private int rowIndex;


        // private  final boolean oneRowWithConflict;

        private InsertQueryRowReader(GeneratedKeyStmt stmt, @Nullable Function<? super CurrentRecord, R> function) {
            this.stmt = stmt;
            this.function = function;
            this.idField = stmt.idField();

            this.idType = this.idField.mappingType();
            this.idSelectionIndex = stmt.idSelectionIndex();
            this.rowSize = stmt.rowSize();
            assert this.idSelectionIndex > -1;
            // this.oneRowWithConflict =   this.rowSize == 1 && stmt.hasConflictClause(); // query don't need
        }


        @Nullable
        private R readOneRow(final CurrentRecord record) {
            final int rowIndex = this.rowIndex;
            if (rowIndex == this.rowSize) {
                throw _Exceptions.insertedRowsAndGenerateIdNotMatch(this.rowSize, rowIndex + 1);
            }

            final int idSelectionIndex = this.idSelectionIndex;
            final Object idValue;
            idValue = record.get(idSelectionIndex, this.idType);
            if (idValue == null) {
                throw _Exceptions.idValueIsNull(rowIndex, this.idField);
            }
            this.stmt.setGeneratedIdValue(rowIndex, idValue);
            this.rowIndex++;

            final Function<? super CurrentRecord, R> function = this.function;

            if (function == null) {
                return null;
            }
            return function.apply(record);
        }


    } // InsertQueryRowReader


    private static abstract class SecondRecordReader<R> {

        private final Session session;

        private final ChildTableMeta<?> childTable;

        private final TwoStmtQueryStmt stmt;

        private final List<R> firstList;

        private final ObjectAccessor accessor;

        private final Class<?>[] columnClassArray;

        private final String[] columnLabelArray;

        private final int[] propIndexArray;

        private final int idSelectionIndex;

        private final Map<Object, R> idToRowMap;

        private Class<?> idClass;


        private SecondRecordReader(Session session, ChildTableMeta<?> childTable,
                                   final TwoStmtQueryStmt stmt, final List<R> firstList) {
            this.session = session;
            this.childTable = childTable;
            this.stmt = stmt;
            this.firstList = firstList;

            final R row = firstList.getFirst();

            this.idSelectionIndex = stmt.idSelectionIndex();
            final List<? extends Selection> selectionList = stmt.selectionList();

            if (stmt.maxColumnSize() > 1) {
                this.accessor = ObjectAccessorFactory.fromInstance(row);
            } else {
                this.accessor = ExecutorSupport.SINGLE_COLUMN_PSEUDO_ACCESSOR;
            }

            final Selection selection = selectionList.get(this.idSelectionIndex);
            if (selection instanceof TypedSelection) {
                this.idClass = ((TypedSelection) selection).typeMeta().mappingType().javaType();
            } else {
                this.idClass = null;
            }


            final int selectionSize = selectionList.size();

            this.columnClassArray = new Class<?>[selectionSize];
            if (row instanceof Map<?, ?>) {
                this.propIndexArray = null;
                this.columnLabelArray = new String[selectionSize];
            } else {
                this.propIndexArray = new int[selectionSize];
                this.columnLabelArray = null;
            }

            // finally
            this.idToRowMap = createIdToRowMap();
        }


        @SuppressWarnings("unchecked")
        public final R readRecord(final CurrentRecord record) {


            final Map<Object, R> idToRowMap = this.idToRowMap;
            final int idSelectionIndex = this.idSelectionIndex;

            Class<?> idClass = this.idClass;
            if (idClass == null) {
                this.idClass = idClass = record.getRecordMeta().getMappingType(idSelectionIndex).javaType();
            }

            final Object id;
            id = record.get(idSelectionIndex, idClass);
            if (id == null) {
                throw _Exceptions.secondStmtIdIsNull(this.stmt.selectionList().get(idSelectionIndex));
            }
            final R row;
            if ((row = idToRowMap.get(id)) == null) {
                String m = String.format("Not found match row for %s(based 1) row id[%s] in first query ", record.rowNumber(), id);
                throw new DataAccessException(m);
            }

            RowFunctions.readRowColumns(this.columnClassArray, this.columnLabelArray, this.propIndexArray, record, row, this.accessor);

            final R finalRow;
            if (row instanceof Map && row instanceof ImmutableSpec) {
                finalRow = (R) _Collections.unmodifiableMap((Map<String, Object>) row);
            } else {
                finalRow = row;
            }
            if (this instanceof ArmySession.SyncSecondRecordReader<R>) {
                ((SyncSecondRecordReader<R>) this).rowCount++;
            } else {
                ReactiveSecondRecordReader.ROW_COUNT.getAndIncrement((ReactiveSecondRecordReader<R>) this);
            }
            return finalRow;
        }

        public final void validateRowCount() {
            final int firstListSize = this.firstList.size();
            final long rowCount;
            if (this instanceof ArmySession.SyncSecondRecordReader<R>) {
                rowCount = ((SyncSecondRecordReader<R>) this).rowCount;
            } else {
                rowCount = ((ReactiveSecondRecordReader<R>) this).rowCount;
            }
            if (rowCount != firstListSize) {
                throw _Exceptions.parentChildRowsNotMatch(this.session, this.childTable, firstListSize, rowCount);
            }
        }

        private Map<Object, R> createIdToRowMap() {
            final ObjectAccessor accessor = this.accessor;
            final boolean singleColumnRow;
            singleColumnRow = accessor == ExecutorSupport.SINGLE_COLUMN_PSEUDO_ACCESSOR;

            final String idLabel;
            if (singleColumnRow) {
                idLabel = null;
            } else {
                idLabel = this.stmt.selectionList().get(this.idSelectionIndex).label();
            }

            final List<R> firstList = this.firstList;
            final int rowSize = firstList.size();
            final Map<Object, R> rowMap = _Collections.hashMapForSize(rowSize);

            Object id;
            R row;
            for (int i = 0; i < rowSize; i++) {

                row = firstList.get(i);
                if (row == null) {
                    // no bug,never here
                    throw new NullPointerException(String.format("%s row is null", i + 1));
                }

                if (singleColumnRow) {
                    id = row;
                } else {
                    id = accessor.get(row, idLabel);
                }

                if (id == null) {
                    // no bug,never here
                    throw new NullPointerException(String.format("%s row id is null", i + 1));
                }

                if (rowMap.putIfAbsent(id, row) != null) {
                    throw new CriteriaException(String.format("%s row id[%s] duplication", i + 1, id));
                }

            } // for loop

            return Collections.unmodifiableMap(rowMap);
        }


    } // SecondRecordReader


    protected static final class SyncSecondRecordReader<R> extends SecondRecordReader<R> {

        private long rowCount;

        public SyncSecondRecordReader(Session session, ChildTableMeta<?> childTable, TwoStmtQueryStmt stmt, List<R> firstList) {
            super(session, childTable, stmt, firstList);
        }

    } // SyncSecondRecordReader


    protected static final class ReactiveSecondRecordReader<R> extends SecondRecordReader<R> {

        @SuppressWarnings("unchecked")
        private static final AtomicLongFieldUpdater<ReactiveSecondRecordReader<?>> ROW_COUNT =
                AtomicLongFieldUpdater.newUpdater((Class<ReactiveSecondRecordReader<?>>) ((Class<?>) ReactiveSecondRecordReader.class), "rowCount");

        private volatile long rowCount = 0;

        public ReactiveSecondRecordReader(Session session, ChildTableMeta<?> childTable, TwoStmtQueryStmt stmt, List<R> firstList) {
            super(session, childTable, stmt, firstList);
        }


    } //ReactiveSecondRecordReader


}
