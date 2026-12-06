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

package io.army.transaction;

import io.army.lang.NonNull;
import io.army.lang.Nullable;
import io.army.option.Option;
import io.army.session.RmSession;
import io.army.session.RmSpec;
import io.army.util._Collections;
import io.army.util._Exceptions;
import io.army.util._StringUtils;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/// This class is package class.
///
/// @since 0.6.0
final class ArmyTransactionInfo implements TransactionInfo {


    static ArmyTransactionInfo noInTransaction(final @Nullable Isolation isolation, final boolean readOnly) {
        if (isolation == null) {
            throw new NullPointerException("isolation must non-null");
        }
        final ArmyTransactionInfo info;
        if (isolation == Isolation.REPEATABLE_READ) {
            info = readOnly ? REPEATABLE_READ_READ : REPEATABLE_READ_WRITE;
        } else if (isolation == Isolation.READ_COMMITTED) {
            info = readOnly ? READ_COMMITTED_READ : READ_COMMITTED_WRITE;
        } else if (isolation == Isolation.SERIALIZABLE) {
            info = readOnly ? SERIALIZABLE_READ : SERIALIZABLE_WRITE;
        } else {
            info = new ArmyTransactionInfo(isolation, readOnly);
        }
        return info;
    }


    static TransactionInfo forRollbackOnly(final TransactionInfo info) {
        if (info.isRollbackOnly()) {
            return info;
        }
        final Map<Option<?>, Object> map;

        map = cloneOptionMap(info);
        map.put(Option.ROLLBACK_ONLY, Boolean.TRUE);

        final ArmyTransactionInfo armyInfo = (ArmyTransactionInfo) info;
        return new ArmyTransactionInfo(armyInfo.inTransaction, armyInfo.isolation, armyInfo.readOnly, map);
    }


    static TransactionInfo forChain(final TransactionInfo info) {
        final Map<Option<?>, Object> map;

        map = cloneOptionMap(info);
        map.put(Option.START_MILLIS, System.currentTimeMillis());

        final ArmyTransactionInfo armyInfo = (ArmyTransactionInfo) info;
        return new ArmyTransactionInfo(armyInfo.inTransaction, armyInfo.isolation, armyInfo.readOnly, map);
    }

    static TransactionInfo forXaEnd(final int flags, final TransactionInfo info) {
        if (info.valueOf(Option.XA_STATES) != XaStates.ACTIVE) {
            throw illegalTransactionIfo();
        }

        final int bitSet = (RmSpec.TM_SUCCESS | RmSpec.TM_FAIL | RmSpec.TM_SUSPEND);
        if ((flags & (~bitSet)) != 0) {
            throw _Exceptions.xaInvalidFlag(null, flags, "end");
        }

        final Map<Option<?>, Object> map;

        final int targetFlags = info.nonNullOf(Option.XA_FLAGS);

        map = cloneOptionMap(info);
        map.put(Option.XA_FLAGS, targetFlags | flags);
        map.put(Option.XA_STATES, XaStates.IDLE);

        final ArmyTransactionInfo armyInfo = (ArmyTransactionInfo) info;
        return new ArmyTransactionInfo(armyInfo.inTransaction, armyInfo.isolation, armyInfo.readOnly, map);
    }

    static TransactionInfo forXaStarWithJoin(final TransactionInfo info) {
        if (info.valueOf(Option.XA_STATES) != XaStates.IDLE) {
            throw illegalTransactionIfo();
        }

        final int targetFlags = info.nonNullOf(Option.XA_FLAGS);
        if ((targetFlags & RmSpec.TM_FAIL) != 0) {
            throw illegalTransactionIfo();
        } else if ((targetFlags & RmSpec.TM_SUCCESS) == 0) {
            throw illegalTransactionIfo();
        }

        final Map<Option<?>, Object> map;

        int newFlags = targetFlags;
        newFlags = newFlags & (~RmSpec.TM_SUCCESS);
        newFlags |= RmSpec.TM_JOIN;

        map = cloneOptionMap(info);
        map.put(Option.XA_FLAGS, newFlags);
        map.put(Option.XA_STATES, XaStates.ACTIVE);

        final ArmyTransactionInfo armyInfo = (ArmyTransactionInfo) info;
        return new ArmyTransactionInfo(armyInfo.inTransaction, armyInfo.isolation, armyInfo.readOnly, map);
    }


    static TransactionInfo forXaResume(final TransactionInfo info) {
        if (info.valueOf(Option.XA_STATES) != XaStates.IDLE
                || info.nonNullOf(Option.XA_FLAGS) != RmSession.TM_SUSPEND) {
            throw illegalTransactionIfo();
        }

        final Map<Option<?>, Object> map;

        map = cloneOptionMap(info);
        map.put(Option.XA_FLAGS, RmSession.TM_RESUME);
        map.put(Option.XA_STATES, XaStates.ACTIVE);

        final ArmyTransactionInfo armyInfo = (ArmyTransactionInfo) info;
        return new ArmyTransactionInfo(armyInfo.inTransaction, armyInfo.isolation, armyInfo.readOnly, map);
    }


    static InfoBuilder infoBuilder(boolean inTransaction, @Nullable Isolation isolation, boolean readOnly) {
        if (isolation == null) {
            throw new NullPointerException("isolation must non-null");
        }
        return new ArmyBuilder(inTransaction, isolation, readOnly);
    }


    private static Map<Option<?>, Object> cloneOptionMap(final TransactionInfo info) {
        if (!(info instanceof ArmyTransactionInfo)) {
            throw unknownImplementation();
        }
        final ArmyTransactionInfo armyInfo = (ArmyTransactionInfo) info;
        if (!armyInfo.inTransaction) {
            throw illegalTransactionIfo();
        }

        final Map<Option<?>, Object> map = _Collections.hashMapForSize(armyInfo.optionSet.size() + 3);
        for (Option<?> option : armyInfo.optionSet) {
            map.put(option, armyInfo.optionFunc.apply(option));
        }
        return map;
    }

    private static IllegalArgumentException unknownImplementation() {
        return new IllegalArgumentException("unknown info implementation");
    }

    private static IllegalArgumentException illegalTransactionIfo() {
        return new IllegalArgumentException("Illegal transaction info");
    }


    private static final ArmyTransactionInfo READ_COMMITTED_WRITE = new ArmyTransactionInfo(Isolation.READ_COMMITTED, false);

    private static final ArmyTransactionInfo REPEATABLE_READ_WRITE = new ArmyTransactionInfo(Isolation.REPEATABLE_READ, false);

    private static final ArmyTransactionInfo SERIALIZABLE_WRITE = new ArmyTransactionInfo(Isolation.SERIALIZABLE, false);

    /*-------------------below read transaction option-------------------*/

    private static final ArmyTransactionInfo READ_COMMITTED_READ = new ArmyTransactionInfo(Isolation.READ_COMMITTED, true);

    private static final ArmyTransactionInfo REPEATABLE_READ_READ = new ArmyTransactionInfo(Isolation.REPEATABLE_READ, true);

    private static final ArmyTransactionInfo SERIALIZABLE_READ = new ArmyTransactionInfo(Isolation.SERIALIZABLE, true);


    private final boolean inTransaction;

    private final Isolation isolation;

    private final boolean readOnly;

    private final Function<Option<?>, ?> optionFunc;

    private final Set<Option<?>> optionSet;


    private ArmyTransactionInfo(Isolation isolation, boolean readOnly) {
        this.inTransaction = false;
        this.isolation = isolation;
        this.readOnly = readOnly;
        this.optionFunc = Option.EMPTY_FUNC;
        this.optionSet = Set.of();
    }


    private ArmyTransactionInfo(boolean inTransaction, Isolation isolation, boolean readOnly, Map<Option<?>, ?> map) {
        this.inTransaction = inTransaction;
        this.isolation = isolation;
        this.readOnly = readOnly;

        if (map.isEmpty()) {
            this.optionFunc = Option.EMPTY_FUNC;
            this.optionSet = Set.of();
        } else {
            final Map<Option<?>, Object> immutableMap = Map.copyOf(map);
            this.optionFunc = immutableMap::get;
            this.optionSet = immutableMap.keySet();
        }


    }


    @Override
    public boolean inTransaction() {
        return this.inTransaction;
    }

    @Override
    public boolean isRollbackOnly() {
        final Function<Option<?>, ?> optionFunc;

        final boolean rollbackOnly;
        if (!this.inTransaction) {
            rollbackOnly = false;
        } else if ((optionFunc = this.optionFunc) == Option.EMPTY_FUNC) {
            rollbackOnly = false;
        } else if (Boolean.TRUE.equals(optionFunc.apply(Option.ROLLBACK_ONLY))) {
            rollbackOnly = true;
        } else {
            final Object flags;
            rollbackOnly = optionFunc.apply(Option.XA_STATES) == XaStates.IDLE
                    && (flags = optionFunc.apply(Option.XA_FLAGS)) instanceof Integer
                    && ((Integer) flags & RmSession.TM_FAIL) != 0;
        }
        return rollbackOnly;
    }

    @NonNull
    @Override
    public Isolation isolation() {
        return this.isolation;
    }

    @Override
    public boolean isReadOnly() {
        return this.readOnly;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T valueOf(final Option<T> option) {
        final Function<Option<?>, ?> func;

        final Object value, temp;
        if ((func = this.optionFunc) == Option.EMPTY_FUNC) {
            value = null;
        } else if ((temp = func.apply(option)) == null) {
            value = null;
        } else if (option.javaType().isInstance(temp)) {
            value = temp;
        } else {
            value = null;
        }
        return (T) value;
    }


    @Override
    public Set<Option<?>> optionSet() {
        return this.optionSet;
    }

    @Override
    public String toString() {
        return _StringUtils.builder(88)
                .append(getClass().getName())
                .append("[name:")
                .append(valueOf(Option.NAME))
                .append(",inTransaction:")
                .append(this.inTransaction)
                .append(",isolation")
                .append(this.isolation.name())
                .append(",readOnly")
                .append(this.readOnly)
                .append(",hash:")
                .append(System.identityHashCode(this))
                .append(",label:")
                .append(valueOf(Option.LABEL))
                .append(']')
                .toString();
    }


    private static final class ArmyBuilder implements InfoBuilder {

        private final boolean inTransaction;

        private final Isolation isolation;

        private final boolean readOnly;

        private Map<Option<?>, Object> optionMap;

        private ArmyBuilder(boolean inTransaction, Isolation isolation, boolean readOnly) {
            this.inTransaction = inTransaction;
            this.isolation = isolation;
            this.readOnly = readOnly;
        }

        @Override
        public <T> InfoBuilder option(final Option<T> option, final @Nullable T value) {
            Map<Option<?>, Object> optionMap = this.optionMap;
            if (optionMap == null && value == null) {
                return this;
            }
            if (optionMap == null) {
                this.optionMap = optionMap = _Collections.hashMap();
            }
            if (value == null) {
                optionMap.remove(option);
            } else {
                optionMap.put(option, value);
            }
            return this;
        }

        @Override
        public InfoBuilder option(final TransactionOption option) {
            if (!this.inTransaction) {
                throw new IllegalArgumentException("not in transaction");
            }
            Map<Option<?>, Object> optionMap = this.optionMap;
            if (optionMap == null) {
                this.optionMap = optionMap = _Collections.hashMap();
            }
            optionMap.put(Option.DEFAULT_ISOLATION, option.isolation() == null);

            final Integer timeoutMillis;
            timeoutMillis = option.valueOf(Option.TIMEOUT_MILLIS);
            if (timeoutMillis != null) {
                optionMap.put(Option.TIMEOUT_MILLIS, timeoutMillis);
            }
            String textValue;
            textValue = option.valueOf(Option.LABEL);
            if (textValue != null) {
                optionMap.put(Option.LABEL, textValue);
            }
            textValue = option.valueOf(Option.NAME);
            if (textValue != null) {
                optionMap.put(Option.NAME, textValue);
            }
            return this;
        }

        @Override
        public InfoBuilder option(final @Nullable Xid xid, final int flags, @Nullable XaStates xaStates,
                                  TransactionOption option) {
            if (xid == null) {
                throw new NullPointerException("xid must be non-null");
            } else if (xaStates == null) {
                throw new NullPointerException("xaStates must be non-null");
            } else if (xaStates == XaStates.PREPARED) {
                throw new IllegalArgumentException(String.format("%s error", xaStates));
            }

            option(option);

            final Map<Option<?>, Object> optionMap = this.optionMap;

            optionMap.put(Option.XID, xid);
            optionMap.put(Option.XA_FLAGS, flags);
            optionMap.put(Option.XA_STATES, xaStates);
            return this;
        }

        @Override
        public TransactionInfo build() {
            final Map<Option<?>, Object> optionMap = this.optionMap;

            if (this.inTransaction) {
                if (optionMap == null || !(optionMap.get(Option.DEFAULT_ISOLATION) instanceof Boolean)) {
                    String m = String.format("inTransaction is true at least contain %s", Option.DEFAULT_ISOLATION);
                    throw new IllegalStateException(m);
                }
                if (!(optionMap.get(Option.START_MILLIS) instanceof Long)) {
                    optionMap.put(Option.START_MILLIS, System.currentTimeMillis());
                }
            }

            final TransactionInfo info;
            if (!this.inTransaction && (optionMap == null || optionMap.size() == 0)) {
                info = noInTransaction(isolation, this.readOnly);
            } else {
                info = new ArmyTransactionInfo(this.inTransaction, this.isolation, this.readOnly, optionMap);
            }
            this.optionMap = null; // must immediately
            return info;
        }

    } // ArmyBuilder


}
