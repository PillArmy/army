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

package io.army.util;

import io.army.lang.Nullable;
import io.army.option.Option;
import io.army.session.RmSession;
import io.army.session.RmSpec;
import io.army.transaction.TransactionInfo;
import io.army.transaction.TransactionOption;
import io.army.transaction.XaStates;
import io.army.transaction.Xid;

import java.util.Objects;

public abstract class RmUtils {

    private RmUtils() {
    }

    public static void notNullXid(RmSpec rmSpec, @Nullable Xid xid) {
        if (xid == null) {
            throw _Exceptions.xidIsNull(rmSpec);
        }
    }

    public static void validateStartFlag(RmSpec rmSpec, final int flags) {
        if (flags != RmSpec.TM_NO_FLAGS
                && flags != RmSpec.TM_JOIN
                && flags != RmSpec.TM_RESUME) {
            throw _Exceptions.xaInvalidFlag(rmSpec, flags, "start");
        } else if ((flags & (~rmSpec.startSupportFlags())) != 0) {
            throw _Exceptions.xaInvalidFlag(rmSpec, flags, "start");
        }
    }

    public static void validateEndFlag(RmSpec rmSpec, final int flags) {
        if (flags != RmSpec.TM_SUCCESS
                && flags != RmSpec.TM_FAIL
                && flags != RmSpec.TM_SUSPEND) {
            throw _Exceptions.xaInvalidFlag(rmSpec, flags, "end");
        } else if ((flags & (~rmSpec.endSupportFlags())) != 0) {
            throw _Exceptions.xaInvalidFlag(rmSpec, flags, "end");
        }

    }

    public static void validateCommitFlag(RmSpec rmSpec, final int flags) {
        if (flags != RmSpec.TM_NO_FLAGS && flags != RmSpec.TM_ONE_PHASE) {
            throw _Exceptions.xaInvalidFlag(rmSpec, flags, "commit");
        } else if ((flags & (~rmSpec.commitSupportFlags())) != 0) {
            throw _Exceptions.xaInvalidFlag(rmSpec, flags, "commit");
        }
    }


    public static void validateRecoverFlag(RmSpec rmSpec, final int flags) {
        if (flags != RmSpec.TM_NO_FLAGS
                && flags != RmSpec.TM_START_RSCAN
                && flags != RmSpec.TM_END_RSCAN) {
            throw _Exceptions.xaInvalidFlag(rmSpec, flags, "recover");
        } else if ((flags & (~rmSpec.recoverSupportFlags())) != 0) {
            throw _Exceptions.xaInvalidFlag(rmSpec, flags, "recover");
        }
    }


    public static TransactionInfo pseudoJoin(RmSpec rmSpec, @Nullable TransactionInfo info, Xid xid) {
        if (info == null) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "join");
        }

        validateJoin(rmSpec, info, xid);

        return TransactionInfo.forXaJoin(info);
    }

    public static void validateJoin(RmSpec rmSpec, @Nullable TransactionInfo info, Xid xid) {
        if (info == null) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "join");
        }

        final int targetFlags = info.nonNullOf(Option.XA_FLAGS);
        final XaStates states = info.nonNullOf(Option.XA_STATES);

        if (!info.nonNullOf(Option.XID).equals(xid)) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "join");
        } else if ((targetFlags & RmSpec.TM_SUCCESS) == 0) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "join");
        } else if (states != XaStates.IDLE) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "join");
        } else if ((targetFlags & RmSpec.TM_FAIL) != 0) {
            throw _Exceptions.xaTransactionRollbackOnly(rmSpec, xid);
        } else if (Boolean.TRUE.equals(info.valueOf(Option.ROLLBACK_ONLY))) {
            throw _Exceptions.xaTransactionRollbackOnly(rmSpec, xid);
        }
    }


    public static Xid validateEnd(RmSpec rmSpec, @Nullable TransactionInfo info, Xid xid) {
        RmUtils.notNullXid(rmSpec, xid);
        if (info == null) {
            throw _Exceptions.rmNoTransaction(rmSpec, xid);
        }

        final XaStates states;
        final Xid targetXid;
        final int targetFlags;

        targetXid = info.nonNullOf(Option.XID);
        states = info.nonNullOf(Option.XA_STATES);
        targetFlags = info.nonNullOf(Option.XA_FLAGS);

        if (!targetXid.equals(xid)) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "end");
        } else if (states != XaStates.ACTIVE) {
            throw _Exceptions.xaTransactionDontSupportEndCommand(rmSpec, targetXid, states); // use infoXid
        } else if ((targetFlags & (RmSpec.TM_SUCCESS | RmSpec.TM_FAIL | RmSpec.TM_SUSPEND)) != 0) {
            throw _Exceptions.xaTransactionDontSupportEndCommand(rmSpec, targetXid, states); // use infoXid
        }

        return targetXid;
    }

    public static Xid validatePrepare(RmSpec rmSpec, @Nullable TransactionInfo info, Xid xid) {
        notNullXid(rmSpec, xid);

        final Xid targetXid;
        final XaStates states;
        final int targetFlags;

        if (info == null || (targetXid = info.valueOf(Option.XID)) == null) {
            throw _Exceptions.rmNoTransaction(rmSpec, xid);
        } else if (!targetXid.equals(xid)) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "prepare");
        } else if ((states = info.nonNullOf(Option.XA_STATES)) != XaStates.IDLE) {
            throw _Exceptions.xaStatesDontSupportPrepareCommand(rmSpec, targetXid, states);
        } else if (((targetFlags = info.nonNullOf(Option.XA_FLAGS)) & RmSession.TM_SUCCESS) == 0) {
            throw _Exceptions.xaStatesDontSupportPrepareCommand(rmSpec, targetXid, states);
        } else if ((targetFlags & RmSession.TM_SUSPEND) != 0) {
            throw _Exceptions.xaStatesDontSupportPrepareCommand(rmSpec, targetXid, states);
        } else if ((targetFlags & RmSession.TM_FAIL) != 0) {
            throw _Exceptions.xaTransactionRollbackOnly(rmSpec, targetXid);
        } else if (Boolean.TRUE.equals(info.valueOf(Option.ROLLBACK_ONLY))) {
            throw _Exceptions.xaTransactionRollbackOnly(rmSpec, targetXid);
        }

        return targetXid;
    }


    public static Xid validateOnePhaseCommit(RmSpec rmSpec, @Nullable TransactionInfo info, Xid xid) {
        notNullXid(rmSpec, xid);

        final Xid targetXid;
        final XaStates states;
        final int targetFlags;

        if (info == null) {
            throw _Exceptions.rmNoTransaction(rmSpec, xid);
        } else if ((targetXid = info.valueOf(Option.XID)) == null || !targetXid.equals(xid)) {
            throw _Exceptions.xaNonCurrentTransaction(rmSpec, xid); // here use xid
        } else if ((states = info.nonNullOf(Option.XA_STATES)) != XaStates.IDLE) {
            throw _Exceptions.xaStatesDontSupportCommitCommand(rmSpec, targetXid, states);
        } else if (((targetFlags = info.nonNullOf(Option.XA_FLAGS)) & RmSession.TM_SUCCESS) == 0) {
            throw _Exceptions.xaStatesDontSupportCommitCommand(rmSpec, targetXid, states);
        } else if ((targetFlags & RmSession.TM_FAIL) != 0) {
            throw _Exceptions.xaTransactionRollbackOnly(rmSpec, targetXid);
        } else if ((targetFlags & RmSession.TM_SUSPEND) != 0) {
            throw _Exceptions.xaStatesDontSupportCommitCommand(rmSpec, targetXid, states);
        } else if (Boolean.TRUE.equals(info.valueOf(Option.ROLLBACK_ONLY))) {
            throw _Exceptions.xaTransactionRollbackOnly(rmSpec, targetXid);
        }

        return targetXid;

    }

    public static void validateOnePhaseRollback(RmSpec rmSpec, TransactionInfo info, Xid targetXid) {

        final XaStates states = info.nonNullOf(Option.XA_STATES);
        if (states != XaStates.IDLE) {
            throw _Exceptions.xaStatesDontSupportRollbackCommand(rmSpec, targetXid, states);
        }

        final int targetFlags;
        targetFlags = info.nonNullOf(Option.XA_FLAGS);

        if ((targetFlags & RmSession.TM_SUCCESS) == 0 && (targetFlags & RmSession.TM_FAIL) == 0) {
            throw _Exceptions.xaStatesDontSupportRollbackCommand(rmSpec, targetXid, states);
        } else if ((targetFlags & RmSession.TM_SUSPEND) != 0) {
            throw _Exceptions.xaStatesDontSupportRollbackCommand(rmSpec, targetXid, states);
        }


    }

    public static void validateResume(RmSpec rmSpec, @Nullable TransactionInfo resumeInfo, Xid xid) {
        if (resumeInfo == null) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "resume");
        }

        if (!resumeInfo.nonNullOf(Option.XID).equals(xid)) {
            throw _Exceptions.xaNonCurrentTransaction(rmSpec, xid); // here use xid
        }

        final int txFlags = resumeInfo.nonNullOf(Option.XA_FLAGS);
        final XaStates states = resumeInfo.nonNullOf(Option.XA_STATES);

        if ((txFlags & RmSpec.TM_SUSPEND) == 0) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "resume");
        } else if (states != XaStates.SUSPENDED) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "resume");
        } else if ((txFlags & RmSpec.TM_FAIL) != 0) {
            throw _Exceptions.xaTransactionRollbackOnly(rmSpec, xid);
        } else if (Boolean.TRUE.equals(resumeInfo.valueOf(Option.ROLLBACK_ONLY))) {
            throw _Exceptions.xaTransactionRollbackOnly(rmSpec, xid);
        }

    }


    public static void validateStartTransactionInfo(final Xid xid, final TransactionInfo info,
                                                    final int flags, final TransactionOption option) {

        // must validate in transaction
        _Assert.isTrue(info.inTransaction(), "info is not in transaction");

        if (flags == RmSession.TM_NO_FLAGS) {
            TransactionInfo.validateTransactionInfo(info, option);
        }

        boolean match;

        match = xid.equals(info.valueOf(Option.XID));
        _Assert.isTrue(match, "xid not equal to info.valueOf(Option.XID)");  // fail ,executor bug


        match = info.valueOf(Option.XA_STATES) == XaStates.ACTIVE;
        _Assert.isTrue(match, "info.valueOf(Option.XA_STATES) not equal to XaStates.ACTIVE");  // fail ,executor bug

        final int txFlags = info.nonNullOf(Option.XA_FLAGS);

        if (flags != RmSession.TM_NO_FLAGS) {
            match = (txFlags & flags) != 0;
            _Assert.isTrue(match, "info XA_FLAGS not match");  // fail ,executor bug
        }

        if ((txFlags & (RmSession.TM_SUCCESS | RmSession.TM_FAIL)) != 0) {
            _Assert.isTrue(match, "info XA_FLAGS not match");  // fail ,executor bug
        }

        match = info.valueOf(Option.ROLLBACK_ONLY) == null;
        _Assert.isTrue(match, "info ROLLBACK_ONLY not null");  // fail ,executor bug


    }

    public static void validateResumeTransactionInfo(final TransactionInfo resumedInfo, final TransactionInfo suspendedInfo) {

        _Assert.isTrue(resumedInfo.inTransaction(), "endedInfo is not in transaction");

        boolean match;
        match = resumedInfo.valueOf(Option.XA_STATES) == XaStates.ACTIVE;
        _Assert.isTrue(match, "resumedInfo XA_STATES not ACTIVE");  // fail ,executor bug

        match = resumedInfo.valueOf(Option.ROLLBACK_ONLY) == null;
        _Assert.isTrue(match, "info ROLLBACK_ONLY not null");  // fail ,executor bug

        int flag;

        flag = resumedInfo.nonNullOf(Option.XA_FLAGS);
        _Assert.isTrue((flag & RmSpec.TM_SUSPEND) == 0, "resumedInfo flags contains suspend");
        _Assert.isTrue((flag & RmSpec.TM_RESUME) != 0, "resumedInfo flags not contains resume");


        flag = suspendedInfo.nonNullOf(Option.XA_FLAGS);
        _Assert.isTrue((flag & RmSpec.TM_SUSPEND) != 0, "suspendInfo flags not contains suspend");

        match = suspendedInfo.valueOf(Option.XA_STATES) == XaStates.SUSPENDED;
        _Assert.isTrue(match, "suspendedInfo XA_STATES not SUSPENDED");  // fail ,executor bug

        validateTransactionInfoCommon(resumedInfo, suspendedInfo);

    }

    public static void validateJoinTransactionInfo(final TransactionInfo joinedInfo, final TransactionInfo succeedInfo) {

        _Assert.isTrue(joinedInfo.inTransaction(), "endedInfo is not in transaction");

        boolean match;
        match = joinedInfo.valueOf(Option.XA_STATES) == XaStates.ACTIVE;
        _Assert.isTrue(match, "joinedInfo XA_STATES not ACTIVE");  // fail ,executor bug

        match = joinedInfo.valueOf(Option.ROLLBACK_ONLY) == null;
        _Assert.isTrue(match, "info ROLLBACK_ONLY not null");  // fail ,executor bug

        int flag;

        flag = joinedInfo.nonNullOf(Option.XA_FLAGS);
        _Assert.isTrue((flag & RmSpec.TM_SUCCESS) == 0, "joinedInfo flags contains success");
        _Assert.isTrue((flag & RmSpec.TM_FAIL) == 0, "joinedInfo flags contains fail");
        _Assert.isTrue((flag & RmSpec.TM_JOIN) != 0, "joinedInfo flags not contains join");


        match = succeedInfo.valueOf(Option.XA_STATES) == XaStates.IDLE;
        _Assert.isTrue(match, "succeedInfo XA_STATES not IDLE");  // fail ,executor bug

        flag = succeedInfo.nonNullOf(Option.XA_FLAGS);
        _Assert.isTrue((flag & RmSpec.TM_SUCCESS) != 0, "succeedInfo flags not contains success");

        validateTransactionInfoCommon(joinedInfo, succeedInfo);
    }


    public static void validateEndTransactionInfo(final TransactionInfo activeInfo, int flags, final @Nullable TransactionInfo endedInfo) {
        Objects.requireNonNull(endedInfo, "endedInfo");

        _Assert.isTrue(endedInfo.inTransaction(), "endedInfo is not in transaction");

        boolean match;

        final int txFlags = endedInfo.nonNullOf(Option.XA_FLAGS);

        match = (txFlags & flags) != 0;  // fail ,executor bug
        _Assert.isTrue(match, "endedInfo flags is not match");

        if ((flags & RmSpec.TM_SUSPEND) != 0) {
            match = endedInfo.valueOf(Option.XA_STATES) == XaStates.SUSPENDED;  // fail ,executor bug
            _Assert.isTrue(match, "endedInfo state not suspended");
        } else {
            match = endedInfo.valueOf(Option.XA_STATES) == XaStates.IDLE;  // fail ,executor bug
            _Assert.isTrue(match, "endedInfo state not idle");
        }

        validateTransactionInfoCommon(endedInfo, activeInfo);

    }


    private static void validateTransactionInfoCommon(TransactionInfo newInfo, TransactionInfo oldInfo) {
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


}
