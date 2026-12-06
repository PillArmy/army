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

import io.army.executor.StmtExecutor;
import io.army.transaction.Xid;

/// This interface is base interface of following :
///
/// - {@link RmSession}
/// - RM {@link StmtExecutor}
///
/// **NOTE** : this interface never extends any interface.
/// see {@code io.army.session.SyncResourceManager}
///
/// ## Support flag contract
///
/// Each `supportXxx` method returns a bit set of the flags that the RM **actually
/// supports for that operation and that have a real effect**. A flag must not be
/// included merely because the RM accepts it without an error; it must change the
/// operation's behavior. A flag that is accepted but ignored must be omitted.
///
/// `TM_NO_FLAGS` is `0` and cannot be represented in a bit set; it is always
/// accepted. Do not reuse the bit set of one operation for another: a flag may be
/// supported by `end` but not by `start`, and vice versa.
///
/// @since 0.6.0

public interface RmSpec {


    /// Use TM_NO_FLAGS to indicate no flags value is selected.
    byte TM_NO_FLAGS = 0;

    /// Caller is joining existing transaction branch.
    int TM_JOIN = 1 << 21;

    /// Ends a recovery scan.
    int TM_END_RSCAN = 1 << 23;

    /// Starts a recovery scan.
    int TM_START_RSCAN = 1 << 24;

    /// Caller is suspending (not ending) its association with
    /// a transaction branch.
    int TM_SUSPEND = 1 << 25;

    /// Disassociates caller from a transaction branch.
    int TM_SUCCESS = 1 << 26;

    /// Caller is resuming association with a suspended
    /// transaction branch.
    int TM_RESUME = 1 << 27;

    /// Disassociates the caller and marks the transaction branch rollback-only.
    int TM_FAIL = 1 << 29;

    /// Caller is using one-phase optimization.
    int TM_ONE_PHASE = 1 << 30;

    /// The transaction branch has been read-only and has been committed.
    byte XA_RDONLY = 3;

    /// The transaction work has been prepared normally.
    byte XA_OK = 0;

    boolean isSupportForget();

    /// Return the flags supported by the RM's `start` operation.
    ///
    /// Only flags that are both supported and effective are included:
    ///
    /// - `TM_JOIN`: the RM can join an existing transaction branch;
    /// - `TM_RESUME`: the RM can resume a branch previously suspended with
    ///   `TM_SUSPEND`.
    ///
    /// `TM_NO_FLAGS` is always accepted and is not part of the bit set. A flag
    /// that the RM accepts but ignores must not be included.
    ///
    /// @return a bit set of `TM_JOIN` / `TM_RESUME`, or `0` when only
    ///         `TM_NO_FLAGS` is supported
    int startSupportFlags();

    /// Return the flags supported by the RM's `end` operation.
    ///
    /// Only flags that are both supported and effective are included:
    ///
    /// - `TM_SUCCESS`: the RM can end a branch successfully;
    /// - `TM_FAIL`: the RM can end a branch as rollback-only;
    /// - `TM_SUSPEND`: the RM can actually suspend a branch and later resume it.
    ///
    /// `TM_SUCCESS` and `TM_FAIL` are normally supported by every RM;
    /// `TM_SUSPEND` is optional. A flag that the RM accepts but ignores must not
    /// be included.
    ///
    /// @return a bit set of `TM_SUCCESS` / `TM_FAIL` / `TM_SUSPEND`
    int endSupportFlags();

    /// Return the flags supported by the RM's `commit` operation.
    ///
    /// Only flags that are both supported and effective are included:
    ///
    /// - `TM_ONE_PHASE`: the RM can use the one-phase commit optimization.
    ///
    /// `TM_NO_FLAGS` (two-phase commit) is always accepted and is not part of the
    /// bit set. A flag that is accepted but ignored must not be included; for
    /// example, do not report `TM_ONE_PHASE` if the RM still performs a prepare
    /// phase internally.
    ///
    /// @return a bit set of `TM_ONE_PHASE`, or `0` when only `TM_NO_FLAGS` is
    ///         supported
    int commitSupportFlags();

    /// Return the flags supported by the RM's `recover` operation.
    ///
    /// Only flags that are both supported and effective are included:
    ///
    /// - `TM_START_RSCAN`: the RM can start a recovery scan;
    /// - `TM_END_RSCAN`: the RM can end a recovery scan.
    ///
    /// `TM_NO_FLAGS` is always accepted and is not part of the bit set. A flag
    /// that the RM accepts but ignores must not be included.
    ///
    /// @return a bit set of `TM_START_RSCAN` / `TM_END_RSCAN`, or `0` when only
    ///         `TM_NO_FLAGS` is supported
    int recoverSupportFlags();


    /// @throws SessionException throw when underlying database session have closed.
    boolean isSameRm(RmSpec s) throws SessionException;

    boolean isRollbackOnly(Xid xid);

    boolean supportsBranchInterleaving();

}
