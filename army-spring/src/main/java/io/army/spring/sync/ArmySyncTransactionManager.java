/*
 * Copyright 2002-present the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * This class is adapted from Spring Framework's
 * {@code org.springframework.transaction.support.AbstractPlatformTransactionManager}
 * (7.1.x), customized for Army's transaction and session model.
 */

package io.army.spring.sync;

import io.army.session.SyncSession;
import org.jspecify.annotations.Nullable;

public sealed interface ArmySyncTransactionManager
        permits ArmySyncLocalSessionTransactionManager, ArmySyncLocalTransactionManager ,ArmySyncRmTransactionManager{

    @Nullable
    SyncSession tryCurrentSession();

}
