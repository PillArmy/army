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
import io.army.transaction.XaStates;
import io.army.transaction.Xid;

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


    public static TransactionInfo simpleHandleXaJoin(RmSpec rmSpec, @Nullable TransactionInfo info, Xid xid) {
        if (info == null) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "join");
        }

        final int targetFlags = info.nonNullOf(Option.XA_FLAGS);
        final XaStates states = info.nonNullOf(Option.XA_STATES);

        if (!xid.equals(info.nonNullOf(Option.XID))) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "join");
        } else if ((targetFlags & RmSpec.TM_FAIL) != 0) {
            throw _Exceptions.xaTransactionRollbackOnly(rmSpec, xid);
        } else if ((targetFlags & RmSpec.TM_SUCCESS) == 0) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "join");
        } else if (states != XaStates.IDLE) {
            throw _Exceptions.xaNotFoundBranch(rmSpec, xid, "join");
        }

        return TransactionInfo.forXaStartJoin(info);
    }

    public static Xid validatePrepare(RmSpec rmSpec, @Nullable TransactionInfo info, Xid xid) {
        notNullXid(rmSpec, xid);

        final Xid targetXid;
        final XaStates states;
        final int targetFlags;

        if (info == null || (targetXid = info.valueOf(Option.XID)) == null) {
            throw _Exceptions.rmNoTransaction(rmSpec, xid);
        } else if (!targetXid.equals(xid)) {
            throw _Exceptions.xaNonCurrentTransaction(rmSpec, xid); // here use xid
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


}
