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

import io.army.executor.RmException;
import io.army.lang.Nullable;
import io.army.transaction.TransactionInfo;
import io.army.transaction.TransactionOption;
import io.army.transaction.Xid;

import java.util.function.Function;

/// This interface representing blocking RM(Resource Manager) {@link SyncSession} in XA transaction.
/// This interface extends {@link RmSession} for support XA interface based on
/// the X/Open CAE Specification (Distributed Transaction Processing: The XA Specification).
/// This document is published by The Open Group and available at
/// <a href="http://www.opengroup.org/public/pubs/catalog/c193.htm">The XA Specification</a>,
/// here ,you can download the pdf about The XA Specification.
/// The instance of this interface is created by {@link SyncSessionFactory.RmSessionBuilder#build()}.
/// Application developer can control XA transaction by following methods :
///
/// - {@link #start(Xid, int)}
/// - {@link #end(Xid, int, Function)}
/// - {@link #prepare(Xid, Function)}
/// - {@link #commit(Xid, int, Function)}
/// - {@link #rollback(Xid, Function)}
/// - {@link #forget(Xid, Function)}
/// - {@link #recoverList(int, Function)}
/// - {@link #recover(int, Function, StreamOption)}
/// - {@link #isSupportForget()}
///
/// and following methods :
///
/// - {@link #inTransaction()}
/// - {@link #hasTransactionInfo()}
/// - {@link #isRollbackOnly()}
/// - {@link #transactionInfo()}
/// - {@link #setTransactionCharacteristics(TransactionOption)}
/// - {@link #startSupportFlags()}
/// - {@link #endSupportFlags()}
/// - {@link #recoverSupportFlags()}
/// - {@link #isSameRm(RmSpec)}
///
/// @see SyncSessionFactory
/// @since 0.6.0
public sealed interface SyncRmSession extends SyncSession, PackageSession.PackageRmSession, SyncResourceManager,
        RmSpec
        permits ArmySyncRmSession {

    void start(Xid xid, int flags, TransactionOption option) throws RmException;

    boolean inTransaction(Xid xid) throws SessionException;

    TransactionInfo transactionInfo(Xid xid);

    @Nullable
    TransactionInfo tryTransactionInfo(Xid xid);

}
