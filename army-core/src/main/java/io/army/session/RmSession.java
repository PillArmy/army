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


import io.army.transaction.Xid;

import java.util.Collection;

/// This interface representing RM(Resource Manager) {@link Session} in XA transaction.
/// This interface is base interface of following :
///
/// - {@code io.army.sync.SyncRmSession}
/// - {@code io.army.reactive.ReactiveRmSession}
///
/// This interface extends {@link Session} for support XA interface based on
/// the X/Open CAE Specification (Distributed Transaction Processing: The XA Specification).
/// This document is published by The Open Group and available at
/// <a href="http://www.opengroup.org/public/pubs/catalog/c193.htm">The XA Specification</a>,
/// here ,you can download the pdf about The XA Specification.
///
/// @since 0.6.0
public sealed interface RmSession extends Session, RmSpec permits PackageSession.PackageRmSession {


    @Override
    boolean inTransaction() throws SessionException;


    @Override
    boolean isRollbackOnly();

    @Override
    void markRollbackOnly();

    @Override
    boolean hasTransactionInfo();

    @Override
    boolean isReadOnlyStatus();

    boolean supportsBranchInterleaving();

    void markRollbackOnly(Xid xid);

    @Override
    boolean isRollbackOnly(Xid xid);

    Collection<Xid> holdXidCollection();


}
