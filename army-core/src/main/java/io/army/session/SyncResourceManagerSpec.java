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

/// This interface is base interface of following :
///
/// - {@link RmSession}
/// - RM {@link StmtExecutor}
///
/// **NOTE** : this interface never extends any interface.
/// see {@code io.army.session.SyncResourceManager}
/// @since 0.6.0

public interface SyncResourceManagerSpec {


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

    /// @return the sub set of {@code  #start(Xid, int, TransactionOption)} support flags(bit set).
    int startSupportFlags();

    /// @return the sub set of {@code #end(Xid, int, Function)} support flags(bit set).
    int endSupportFlags();

    /// @return the sub set of {@code #commit(Xid, int, Function)} support flags(bit set).
    int commitSupportFlags();

    /// @return the sub set of {@code #recover(int, Function)} support flags(bit set).
    int recoverSupportFlags();


    /// @throws SessionException throw when underlying database session have closed.
    boolean isSameRm(SyncResourceManagerSpec s) throws SessionException;

}
