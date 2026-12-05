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

package io.army.spring.sync;

import io.army.session.SyncResourceManager;
import io.army.transaction.Xid;
import org.springframework.transaction.TransactionException;

public interface SyncXaTransactionManager {


    boolean inTransaction();

    void enlist(SyncResourceManager rm, boolean closeOnTmEnd) throws TransactionException;

    void branchWorkDone(Xid xid) throws TransactionException;

    void branchWorkRollback(Xid xid) throws TransactionException;

}
