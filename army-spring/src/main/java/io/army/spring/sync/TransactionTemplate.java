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

import org.jspecify.annotations.Nullable;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

import java.util.function.Consumer;

public interface TransactionTemplate extends TransactionOperations {

    <T extends @Nullable Object> T execute(boolean readOnly, TransactionCallback<T> action)
            throws TransactionException;

    <T extends @Nullable Object> T execute(Isolation isolation, boolean readOnly, TransactionCallback<T> action)
            throws TransactionException;

    /// Execute a single-statement operation with `PROPAGATION_SUPPORTS`.
    ///
    /// The actual `TransactionDefinition` is:
    ///
    /// ```java
    /// TransactionTemplate.of(Propagation.SUPPORTS, Isolation.DEFAULT, readOnly)
    /// ```
    ///
    /// With no outer transaction, this definition binds an Army session without
    /// starting a database transaction; with an outer transaction, the operation
    /// joins it. This method is intended for a `PlatformTransactionManager` that is
    /// a subclass of `io.army.spring.sync.AbstractArmySyncTransactionManager`, for
    /// example `ArmySyncLocalSessionTransactionManager`.
    ///
    /// If the configured manager is not such a subclass, it may not bind an Army
    /// session when no outer transaction exists. A DAO that calls
    /// {@link io.army.session.SyncSessionContext#currentSession()} can then throw
    /// {@link io.army.session.NoCurrentSessionException} with the
    /// "no current session" message.
    ///
    /// `Isolation.DEFAULT` means the operation uses the outer transaction's
    /// isolation; it does not request a stronger level. If
    /// `validateExistingTransactionForSupports` is enabled, a read-write
    /// `executeSingle` cannot join a read-only outer transaction.
    ///
    /// Use this method to simplify a single-statement operation instead of building
    /// a `TransactionDefinition` and calling
    /// `execute(TransactionDefinition, TransactionCallback)`.
    ///
    /// Example:
    ///
    /// ```java
    /// final User user;
    /// user = this.transactionTemplate.executeSingle(true,
    ///         _ -> this.userDao.findById(userId));
    /// ```
    ///
    /// @param readOnly whether the operation is read-only
    /// @param action   the operation to execute
    /// @param <T>      the result type
    /// @return the result of `action`, possibly `null`
    /// @throws TransactionException if transaction management fails
    /// @see AbstractArmySyncTransactionManager#setValidateExistingTransactionForSupports(boolean)
    /// @see #executeSingleNonNull(boolean, TransactionCallback)
    /// @see #of(Propagation, Isolation, boolean)
    <T extends @Nullable Object> T executeSingle(boolean readOnly, TransactionCallback<T> action)
            throws TransactionException;

    <T extends @Nullable Object> T execute(TransactionDefinition definition, TransactionCallback<T> action)
            throws TransactionException;


    <T> T executeNonNull(boolean readOnly, TransactionCallback<T> action)
            throws TransactionException;


    <T> T executeNonNull(Isolation isolation, boolean readOnly, TransactionCallback<T> action)
            throws TransactionException;

    /// Execute a single-statement operation with `PROPAGATION_SUPPORTS` and reject a
    /// `null` result.
    ///
    /// The actual `TransactionDefinition` is:
    ///
    /// ```java
    /// TransactionTemplate.of(Propagation.SUPPORTS, Isolation.DEFAULT, readOnly)
    /// ```
    ///
    /// With no outer transaction, this definition binds an Army session without
    /// starting a database transaction; with an outer transaction, the operation
    /// joins it. This method is intended for a `PlatformTransactionManager` that is
    /// a subclass of `io.army.spring.sync.AbstractArmySyncTransactionManager`, for
    /// example `ArmySyncLocalSessionTransactionManager`.
    ///
    /// If the configured manager is not such a subclass, it may not bind an Army
    /// session when no outer transaction exists. A DAO that calls
    /// {@link io.army.session.SyncSessionContext#currentSession()} can then throw
    /// {@link io.army.session.NoCurrentSessionException} with the
    /// "no current session" message.
    ///
    /// `Isolation.DEFAULT` means the operation uses the outer transaction's
    /// isolation; it does not request a stronger level. If
    /// `validateExistingTransactionForSupports` is enabled, a read-write
    /// `executeSingleNoNull` cannot join a read-only outer transaction.
    ///
    /// This method delegates to `executeSingle(boolean, TransactionCallback)` and
    /// throws `NullPointerException` when `action` returns `null`.
    ///
    /// Example:
    ///
    /// ```java
    /// final User user;
    /// user = this.transactionTemplate.executeSingleNoNull(true,
    ///         _ -> this.userDao.getById(userId));
    /// ```
    ///
    /// @param readOnly whether the operation is read-only
    /// @param action   the operation to execute
    /// @param <T>      the result type
    /// @return the non-null result of `action`
    /// @throws TransactionException if transaction management fails
    /// @throws NullPointerException if `action` returns `null`
    /// @see AbstractArmySyncTransactionManager#setValidateExistingTransactionForSupports(boolean)
    /// @see #executeSingle(boolean, TransactionCallback)
    /// @see #of(Propagation, Isolation, boolean)
    <T> T executeSingleNonNull(boolean readOnly, TransactionCallback<T> action)
            throws TransactionException;

    <T> T executeNonNull(TransactionDefinition definition, TransactionCallback<T> action)
            throws TransactionException;


    void executeWithoutResult(boolean readOnly, Consumer<TransactionStatus> action)
            throws TransactionException;

    void executeWithoutResult(Isolation isolation, boolean readOnly, Consumer<TransactionStatus> action)
            throws TransactionException;


    void executeWithoutResult(TransactionDefinition definition, Consumer<TransactionStatus> action)
            throws TransactionException;

    void executeSingleWithoutResult(Consumer<TransactionStatus> action)
            throws TransactionException;

    boolean isSupportsExecuteSingle();


    // below static method
    //
    //


    static TransactionDefinition singleDefinition(boolean readOnly) {
        final DefaultTransactionDefinition definition = new DefaultTransactionDefinition();

        definition.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS); // Propagation must be SUPPORTS
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_DEFAULT);
        definition.setReadOnly(readOnly);

        return definition;
    }


    static TransactionDefinition of(Isolation isolation, boolean readOnly) {
        // here , Propagation must be REQUIRED
        return TransactionTemplate.of(Propagation.REQUIRED, isolation, readOnly);
    }

    static TransactionDefinition of(Propagation propagation, Isolation isolation, boolean readOnly) {
        return of(propagation, isolation, readOnly, TransactionDefinition.TIMEOUT_DEFAULT);
    }

    static TransactionDefinition of(Propagation propagation, Isolation isolation, boolean readOnly, int timeout) {
        final DefaultTransactionDefinition definition = new DefaultTransactionDefinition();

        definition.setPropagationBehavior(propagation.value());
        definition.setIsolationLevel(isolation.value());
        definition.setReadOnly(readOnly);
        definition.setTimeout(timeout);

        return definition;
    }


}
