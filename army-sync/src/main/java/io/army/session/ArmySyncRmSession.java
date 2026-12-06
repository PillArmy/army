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

import io.army.executor.DriverSpiHolder;
import io.army.executor.SyncRmExecutor;
import io.army.lang.Nullable;
import io.army.option.Option;
import io.army.result.ChildUpdateException;
import io.army.transaction.TransactionInfo;
import io.army.transaction.TransactionOption;
import io.army.transaction.XaStates;
import io.army.transaction.Xid;
import io.army.util.RmUtils;
import io.army.util._Assert;
import io.army.util._Collections;
import io.army.util._Exceptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/// This class is a implementation of {@link SyncRmSession}
///
/// @see ArmySyncSessionFactory
/// @since 0.6.0
non-sealed class ArmySyncRmSession extends ArmySyncSession implements SyncRmSession {

    static ArmySyncRmSession create(ArmySyncSessionFactory.RmBuilder builder) {
        final ArmySyncRmSession session;
        if (builder.inOpenDriverSpi()) {
            session = new OpenDriverSpiSession(builder);
        } else {
            session = new ArmySyncRmSession(builder);
        }
        return session;
    }

    private static final Logger LOG = LoggerFactory.getLogger(ArmySyncRmSession.class);

    private final TransactionOption transactionOption;

    private final Map<Xid, TransactionInfo> transactionInfoMap;

    /// private constructor
    private ArmySyncRmSession(ArmySyncSessionFactory.RmBuilder builder) {
        super(builder);
        final TransactionOption option = builder.transactionOption;
        this.transactionOption = Objects.requireNonNullElseGet(option, TransactionOption::option);
        _Assert.isTrue(this.executor instanceof SyncRmExecutor, "executor must be SyncRmExecutor");

        this.transactionInfoMap = _Collections.hashMapForSize(2);
    }


    @Override
    public final boolean hasMultiTransaction() {
        return this.transactionInfoMap.size() > 1;
    }

    @Override
    public final boolean inTransaction() {
        final Map<Xid, TransactionInfo> map = this.transactionInfoMap;
        final int branchCount = map.size();

        final boolean in;
        if (branchCount == 1) {
            in = map.values().iterator().next().inTransaction();
        } else if (branchCount == 0) {
            in = false;
        } else {
            throw _Exceptions.rmSessionMultiBranch(this, "inTransaction");
        }
        return in;
    }


    @Override
    public final TransactionInfo transactionInfo() {
        final Map<Xid, TransactionInfo> map = this.transactionInfoMap;
        final int branchCount = map.size();

        final TransactionInfo info;
        if (branchCount == 1) {
            info = map.values().iterator().next();
        } else if (branchCount == 0) {
            throw _Exceptions.noTransaction(this);
        } else {
            throw _Exceptions.rmSessionMultiBranch(this, "transactionInfo");
        }
        return info;
    }

    @Override
    public final boolean isReadOnlyStatus() {
        if (this.readonly) {
            return true;
        }
        final Map<Xid, TransactionInfo> map = this.transactionInfoMap;
        final int branchCount = map.size();

        final boolean readOnly;

        if (branchCount == 1) {
            readOnly = map.values().iterator().next().isReadOnly();
        } else if (branchCount == 0) {
            readOnly = false;
        } else {
            throw _Exceptions.rmSessionMultiBranch(this, "isReadOnlyStatus");
        }
        return readOnly;
    }

    @Override
    public final boolean hasTransactionInfo() {
        return !this.transactionInfoMap.isEmpty();
    }

    @Override
    public final boolean isRollbackOnly() {
        final Map<Xid, TransactionInfo> map = this.transactionInfoMap;
        final int branchCount = map.size();

        final boolean rollbackOnly;
        if (branchCount == 1) {
            rollbackOnly = map.values().iterator().next().isRollbackOnly();
        } else if (branchCount == 0) {
            rollbackOnly = false;
        } else {
            throw _Exceptions.rmSessionMultiBranch(this, "isRollbackOnly");
        }
        return rollbackOnly;
    }

    @Override
    public final void markRollbackOnly() {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }

        final Map<Xid, TransactionInfo> map = this.transactionInfoMap;
        final int branchCount = map.size();

        if (branchCount == 1) {
            final TransactionInfo info = map.values().iterator().next();
            map.put(info.nonNullOf(Option.XID), TransactionInfo.markRollbackOnly(info));
        } else if (branchCount > 1) {
            throw _Exceptions.rmSessionMultiBranch(this, "markRollbackOnly");
        }

    }

    @Override
    public final boolean inTransaction(Xid xid) throws SessionException {
        final TransactionInfo info;
        info = this.transactionInfoMap.get(xid);
        return info != null && info.inTransaction();
    }

    @Override
    public final TransactionInfo transactionInfo(Xid xid) {
        final TransactionInfo info;
        info = this.transactionInfoMap.get(xid);
        if (info == null) {
            throw _Exceptions.rmNoTransaction(this, xid);
        }
        return info;
    }

    @Nullable
    @Override
    public final TransactionInfo tryTransactionInfo(Xid xid) {
        return this.transactionInfoMap.get(xid);
    }

    @Override
    public final void markRollbackOnly(Xid xid) {
        final TransactionInfo info = this.transactionInfoMap.get(xid);
        if (info != null) {
            this.transactionInfoMap.put(info.nonNullOf(Option.XID), TransactionInfo.markRollbackOnly(info));
        }
    }

    @Override
    public final boolean isRollbackOnly(Xid xid) {
        final TransactionInfo info = this.transactionInfoMap.get(xid);
        return info != null && info.isRollbackOnly();
    }

    @Override
    public final Collection<Xid> holdXidCollection() {
        return this.transactionInfoMap.keySet();
    }


    @Override
    public final void start(final Xid xid, final int flags) {
        this.start(xid, flags, this.transactionOption);
    }

    @Override
    public final void start(final Xid xid, final int flags, final TransactionOption option) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }

        RmUtils.notNullXid(this, xid);
        RmUtils.validateStartFlag(this, flags);

        final TransactionInfo resumeInfo, joinInfo;
        switch (flags) {
            case RmSpec.TM_NO_FLAGS: {
                if (this.transactionInfoMap.get(xid) != null) {
                    throw _Exceptions.existsTransaction(this, xid);
                }
                resumeInfo = joinInfo = null;
            }
            break;
            case RmSpec.TM_RESUME: {
                if ((resumeInfo = this.transactionInfoMap.get(xid)) == null) {
                    throw _Exceptions.xaNotFoundBranch(this, xid, "resume");
                }

                final int txFlags;
                txFlags = resumeInfo.nonNullOf(Option.XA_FLAGS);
                final XaStates states = resumeInfo.nonNullOf(Option.XA_STATES);

                if ((txFlags & RmSpec.TM_SUSPEND) == 0) {
                    throw _Exceptions.xaNotFoundBranch(this, xid, "resume");
                } else if (states != XaStates.SUSPENDED) {
                    throw _Exceptions.xaNotFoundBranch(this, xid, "resume");
                }

                joinInfo = null;
            }
            break;
            case RmSpec.TM_JOIN: {
                if ((joinInfo = this.transactionInfoMap.get(xid)) == null) {
                    throw _Exceptions.xaNotFoundBranch(this, xid, "join");
                }

                final int txFlags;
                txFlags = joinInfo.nonNullOf(Option.XA_FLAGS);
                final XaStates states = joinInfo.nonNullOf(Option.XA_STATES);

                if ((txFlags & RmSpec.TM_FAIL) != 0) {
                    throw _Exceptions.xaTransactionRollbackOnly(this, xid);
                } else if ((txFlags & RmSpec.TM_SUCCESS) == 0) {
                    throw _Exceptions.xaNotFoundBranch(this, xid, "join");
                } else if (states != XaStates.IDLE) {
                    throw _Exceptions.xaNotFoundBranch(this, xid, "join");
                }

                resumeInfo = null;
            }
            break;
            default:
                throw _Exceptions.xaInvalidFlag(this, flags, "start");

        } // switch


        final TransactionInfo info;
        try {
            info = ((SyncRmExecutor) this.executor).start(xid, flags, option, Option.EMPTY_FUNC);
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }

        assertXaStartTransaction(xid, info, flags, option);

        if (resumeInfo != null) {
            assertXaResumeTransactionInfo(info, resumeInfo);
            if (this.transactionInfoMap.put(xid, info) != resumeInfo) {
                throw _Exceptions.concurrentModification(this);
            }
        } else if (joinInfo != null) {
            assertXaJoinTransactionInfo(info, joinInfo);
            if (this.transactionInfoMap.put(xid, info) != joinInfo) {
                throw _Exceptions.concurrentModification(this);
            }
        } else if (this.transactionInfoMap.put(xid, info) != null) {
            throw _Exceptions.concurrentModification(this);
        }

    }


    @Override
    public final void end(final Xid xid, final int flags, Function<Option<?>, ?> optionFunc) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }

        RmUtils.notNullXid(this, xid);
        RmUtils.validateEndFlag(this, flags);

        final TransactionInfo targetInfo;
        targetInfo = this.transactionInfoMap.get(xid);

        if (targetInfo == null) {
            throw _Exceptions.rmNoTransaction(this, xid);
        }

        final XaStates states;
        final Xid targetXid;

        targetXid = targetInfo.nonNullOf(Option.XID);
        if ((states = targetInfo.nonNullOf(Option.XA_STATES)) != XaStates.ACTIVE) {
            throw _Exceptions.xaTransactionDontSupportEndCommand(this, targetXid, states); // use infoXid
        }

        final TransactionInfo info;
        try {
            info = ((SyncRmExecutor) this.executor).end(targetXid, flags, optionFunc, Option.EMPTY_FUNC); // use infoXid
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }

        assertXaEndTransactionInfo(targetInfo, flags, info);

        if (this.transactionInfoMap.put(targetXid, info) != targetInfo) {
            throw _Exceptions.concurrentModification(this);
        }


    }


    @Override
    public final int prepare(final Xid xid, Function<Option<?>, ?> optionFunc) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }

        RmUtils.notNullXid(this, xid);

        final TransactionInfo targetInfo;
        targetInfo = this.transactionInfoMap.get(xid);
        if (targetInfo == null) {
            throw _Exceptions.rmNoTransaction(this, xid);
        }

        final XaStates states;
        final Xid targetXid;
        final int targetFlags;

        targetXid = targetInfo.nonNullOf(Option.XID);
        targetFlags = targetInfo.nonNullOf(Option.XA_FLAGS);
        states = targetInfo.nonNullOf(Option.XA_STATES);

        if (states != XaStates.IDLE) {
            throw _Exceptions.xaStatesDontSupportPrepareCommand(this, targetXid, states); // use infoXid
        } else if ((targetFlags & RmSpec.TM_FAIL) != 0) {
            throw _Exceptions.xaTransactionRollbackOnly(this, targetXid);
        } else if ((targetFlags & RmSession.TM_SUSPEND) != 0) {
            throw _Exceptions.xaStatesDontSupportPrepareCommand(this, targetXid, states);
        } else if ((targetFlags & RmSpec.TM_SUCCESS) == 0) {
            throw _Exceptions.xaStatesDontSupportPrepareCommand(this, targetXid, states);
        } else if (Boolean.TRUE.equals(targetInfo.valueOf(Option.ROLLBACK_ONLY))) {
            throw _Exceptions.xaTransactionRollbackOnly(this, xid);
        }

        final int prepareResult;
        try {
            prepareResult = ((SyncRmExecutor) this.executor).prepare(targetXid, optionFunc, Option.EMPTY_FUNC); // use infoXid
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }

        if (this.transactionInfoMap.remove(targetXid) != targetInfo) {
            throw _Exceptions.concurrentModification(this);
        }
        return prepareResult;
    }

    @Override
    public final void commit(final @Nullable Xid xid, final int flags, Function<Option<?>, ?> optionFunc) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }

        RmUtils.notNullXid(this, xid);
        RmUtils.validateCommitFlag(this, flags);


        final TransactionInfo targetInfo;
        targetInfo = this.transactionInfoMap.get(xid);

        final XaStates targetStates;
        final Xid targetXid;
        final int targetFlags;

        if ((flags & RmSpec.TM_ONE_PHASE) == 0) { // two-phase commit
            if (targetInfo != null) {
                throw _Exceptions.xaStatesDontSupportCommitCommand(this, xid);
            }
            targetXid = xid;
        } else if (targetInfo == null) {
            throw _Exceptions.rmNoTransaction(this, xid);
        } else if ((targetStates = targetInfo.nonNullOf(Option.XA_STATES)) != XaStates.IDLE) {
            throw _Exceptions.xaStatesDontSupportCommitCommand(this, xid, targetStates);
        } else if ((targetXid = targetInfo.valueOf(Option.XID)) == null) {
            throw _Exceptions.xaStatesDontSupportCommitCommand(this, xid, targetStates);
        } else if (((targetFlags = targetInfo.nonNullOf(Option.XA_FLAGS)) & RmSession.TM_FAIL) != 0) {
            throw _Exceptions.xaTransactionRollbackOnly(this, xid);
        } else if ((targetFlags & RmSession.TM_SUCCESS) == 0) {
            throw _Exceptions.xaStatesDontSupportCommitCommand(this, xid, targetStates);
        } else if ((targetFlags & RmSession.TM_SUSPEND) != 0) {
            throw _Exceptions.xaStatesDontSupportCommitCommand(this, xid, targetStates);
        } else if (Boolean.TRUE.equals(targetInfo.valueOf(Option.ROLLBACK_ONLY))) {
            throw _Exceptions.xaTransactionRollbackOnly(this, xid);
        }

        try {
            ((SyncRmExecutor) this.executor).commit(targetXid, flags, optionFunc, Option.EMPTY_FUNC); // use xid
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }

        if ((flags & RmSpec.TM_ONE_PHASE) != 0
                && this.transactionInfoMap.remove(targetXid) != targetInfo) {
            throw _Exceptions.concurrentModification(this);
        }


    }

    @Override
    public final void rollback(final Xid xid, Function<Option<?>, ?> optionFunc) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }
        RmUtils.notNullXid(this, xid);

        final TransactionInfo targetInfo;
        targetInfo = this.transactionInfoMap.get(xid);

        final XaStates states;
        final Xid targetXid;

        if (targetInfo == null) {
            targetXid = xid;
        } else if ((states = targetInfo.valueOf(Option.XA_STATES)) == null) {
            throw _Exceptions.xaStatesDontSupportRollbackCommand(this, xid, null);
        } else if (states != XaStates.IDLE && states != XaStates.PREPARED) {
            throw _Exceptions.xaStatesDontSupportRollbackCommand(this, xid, states);
        } else if ((targetXid = targetInfo.valueOf(Option.XID)) == null) {
            throw _Exceptions.xaStatesDontSupportRollbackCommand(this, null, states);
        } else if ((targetInfo.nonNullOf(Option.XA_FLAGS) & RmSession.TM_SUSPEND) != 0) {
            throw _Exceptions.xaStatesDontSupportRollbackCommand(this, targetXid, states);
        }

        try {
            ((SyncRmExecutor) this.executor).rollback(targetXid, optionFunc, Option.EMPTY_FUNC);  // use infoXid
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }

        if (targetInfo != null && this.transactionInfoMap.remove(targetXid) != targetInfo) {
            throw _Exceptions.concurrentModification(this);
        }

    }

    @Override
    public final void forget(final Xid xid, Function<Option<?>, ?> optionFunc) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        } else if (!isSupportForget()) {
            throw _Exceptions.xaDontSupportForget(this);
        }

        RmUtils.notNullXid(this, xid);

        try {
            ((SyncRmExecutor) this.executor).forget(xid, optionFunc, Option.EMPTY_FUNC);
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }

    }

    @Override
    public final List<Xid> recoverList(int flags, Function<Option<?>, ?> optionFunc) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }
        try (Stream<Xid> stream = recover(flags, optionFunc, ArmyStreamOptions.DEFAULT)) {
            return stream.collect(Collectors.toCollection(_Collections::arrayList));
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }
    }

    @Override
    public final Stream<Xid> recover(int flags, Function<Option<?>, ?> optionFunc, StreamOption option) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }
        RmUtils.validateRecoverFlag(this, flags);

        try {
            return ((SyncRmExecutor) this.executor).recover(flags, optionFunc, option, Option.EMPTY_FUNC);
        } catch (SessionException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wrapSessionError(e);
        }
    }


    @Override
    public final boolean isSupportForget() {
        return ((SyncRmExecutor) this.executor).isSupportForget();
    }

    @Override
    public final int startSupportFlags() {
        return ((SyncRmExecutor) this.executor).startSupportFlags();
    }

    @Override
    public final int endSupportFlags() {
        return ((SyncRmExecutor) this.executor).endSupportFlags();
    }

    @Override
    public final int commitSupportFlags() {
        return ((SyncRmExecutor) this.executor).commitSupportFlags();
    }

    @Override
    public final int recoverSupportFlags() {
        return ((SyncRmExecutor) this.executor).recoverSupportFlags();
    }

    @Override
    public boolean supportsBranchInterleaving() {
        return ((SyncRmExecutor) this.executor).supportsBranchInterleaving();
    }

    @Override
    public final boolean isSameRm(final RmSpec s) {
        if (isClosed()) {
            throw _Exceptions.sessionClosed(this);
        }
        final boolean match;
        if (s == this) {
            match = true;
        } else if (s instanceof ArmySyncRmSession) {
            match = ((SyncRmExecutor) this.executor).isSameRm((SyncRmExecutor) ((ArmySyncRmSession) s).executor);
        } else {
            match = false;
        }
        return match;
    }

    /*-------------------below protected template methods -------------------*/

    @Override
    protected final Logger getLogger() {
        return LOG;
    }

    @Override
    protected final TransactionInfo obtainTransactionInfo() {
        throw new UnsupportedOperationException();
    }


    @Override
    protected void rollbackOnlyOnError(ChildUpdateException cause) {
        markRollbackOnly();
    }


    private static final class OpenDriverSpiSession extends ArmySyncRmSession implements DriverSpiHolder {

        private OpenDriverSpiSession(ArmySyncSessionFactory.RmBuilder builder) {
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
