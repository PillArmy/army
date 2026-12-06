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
import io.army.session.RmSpec;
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


}
