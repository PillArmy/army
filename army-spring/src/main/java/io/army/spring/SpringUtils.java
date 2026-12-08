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

package io.army.spring;

import io.army.session.Session;
import io.army.session.SessionException;
import io.army.transaction.Isolation;
import org.jspecify.annotations.Nullable;
import org.springframework.core.NestedRuntimeException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.Propagation;

import java.io.Closeable;
import java.util.Objects;

public abstract class SpringUtils {

    private SpringUtils() {
        throw new UnsupportedOperationException();
    }


    public static NestedRuntimeException wrapSessionError(SessionException ex) {
        return wrapSessionError(ex, null);
    }

    public static NestedRuntimeException wrapSessionError(SessionException ex, @Nullable String txLabel) {
        return new org.springframework.dao.DataAccessException(ex.getMessage(), ex) {

        };
    }


    public static IllegalTransactionStateException unexpectedTransactionEnd(String operation, Session session, @Nullable String txLabel) {
        String m = String.format("%s transaction have ended, please check you code.", session);
        return new IllegalTransactionStateException(m);
    }

    public static org.springframework.transaction.IllegalTransactionStateException unexpectedTransactionStart(Session session) {
        String m = String.format("%s transaction have started , please check you code.", session);
        return new IllegalTransactionStateException(m);
    }


    public static String transactionDefinitionToString(TransactionDefinition definition) {
        return String.format("TransactionDefinition[name:%s,readOnly:%s,isolation:%s,propagation:%s]",
                definition.getName(),
                definition.isReadOnly(),
                toSpringIsolation(definition.getIsolationLevel()),
                toSpringPropagation(definition.getPropagationBehavior())

        );
    }


    /// Convert a Spring isolation constant to the matching
    /// {@link org.springframework.transaction.annotation.Isolation} enum.
    ///
    /// @param springIsolation one of the isolation constants declared by
    ///                        {@link TransactionDefinition}
    /// @return the matching Spring isolation enum
    /// @throws IllegalArgumentException throw when the isolation constant is unknown
    public static org.springframework.transaction.annotation.Isolation toSpringIsolation(final int springIsolation) {
        return switch (springIsolation) {
            case TransactionDefinition.ISOLATION_DEFAULT ->
                    org.springframework.transaction.annotation.Isolation.DEFAULT;
            case TransactionDefinition.ISOLATION_READ_UNCOMMITTED ->
                    org.springframework.transaction.annotation.Isolation.READ_UNCOMMITTED;
            case TransactionDefinition.ISOLATION_READ_COMMITTED ->
                    org.springframework.transaction.annotation.Isolation.READ_COMMITTED;
            case TransactionDefinition.ISOLATION_REPEATABLE_READ ->
                    org.springframework.transaction.annotation.Isolation.REPEATABLE_READ;
            case TransactionDefinition.ISOLATION_SERIALIZABLE ->
                    org.springframework.transaction.annotation.Isolation.SERIALIZABLE;
            default ->
                    throw new IllegalArgumentException(String.format("unknown springIsolation[%s]", springIsolation));
        };
    }


    /// Convert a Spring propagation constant to the matching {@link Propagation} enum.
    ///
    /// @param springPropagation one of the propagation constants declared by
    ///                          {@link TransactionDefinition}
    /// @return the matching Spring propagation enum
    /// @throws IllegalArgumentException throw when the propagation constant is unknown
    public static Propagation toSpringPropagation(final int springPropagation) {
        return switch (springPropagation) {
            case TransactionDefinition.PROPAGATION_REQUIRED -> Propagation.REQUIRED;
            case TransactionDefinition.PROPAGATION_SUPPORTS -> Propagation.SUPPORTS;
            case TransactionDefinition.PROPAGATION_MANDATORY -> Propagation.MANDATORY;
            case TransactionDefinition.PROPAGATION_REQUIRES_NEW -> Propagation.REQUIRES_NEW;
            case TransactionDefinition.PROPAGATION_NOT_SUPPORTED -> Propagation.NOT_SUPPORTED;
            case TransactionDefinition.PROPAGATION_NEVER -> Propagation.NEVER;
            case TransactionDefinition.PROPAGATION_NESTED -> Propagation.NESTED;
            default ->
                    throw new IllegalArgumentException(String.format("unknown springPropagation[%s]", springPropagation));
        };
    }


    @Nullable
    public static Isolation toArmyIsolation(final int springIsolation) {
        return switch (springIsolation) {
            case TransactionDefinition.ISOLATION_REPEATABLE_READ -> Isolation.REPEATABLE_READ;
            case TransactionDefinition.ISOLATION_READ_COMMITTED -> Isolation.READ_COMMITTED;
            case TransactionDefinition.ISOLATION_SERIALIZABLE -> Isolation.SERIALIZABLE;
            case TransactionDefinition.ISOLATION_READ_UNCOMMITTED -> Isolation.READ_UNCOMMITTED;
            case TransactionDefinition.ISOLATION_DEFAULT -> null;
            default ->
                    throw new IllegalArgumentException(String.format("unknown springIsolation[%s]", springIsolation));
        };
    }


    public static int armyIsolationToSpringIsolationLevel(final Isolation isolation) {
        Objects.requireNonNull(isolation);

        final int springIsolationLevel;
        if (isolation.equals(io.army.transaction.Isolation.READ_COMMITTED)) {
            springIsolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED;
        } else if (isolation.equals(io.army.transaction.Isolation.REPEATABLE_READ)) {
            springIsolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ;
        } else if (isolation.equals(io.army.transaction.Isolation.SERIALIZABLE)) {
            springIsolationLevel = TransactionDefinition.ISOLATION_SERIALIZABLE;
        } else if (isolation.equals(io.army.transaction.Isolation.READ_UNCOMMITTED)) {
            springIsolationLevel = TransactionDefinition.ISOLATION_READ_UNCOMMITTED;
        } else {
            springIsolationLevel = TransactionDefinition.ISOLATION_DEFAULT;
        }
        return springIsolationLevel;
    }

    public static void closeResource(final Closeable session, final Throwable cause) {
        try {
            session.close();
        } catch (Exception e) {
            cause.addSuppressed(e);
        }
    }


    @Nullable
    public static Throwable closeResourceInSequence(final Closeable resource, @Nullable Throwable cause) {
        try {
            resource.close();
        } catch (RuntimeException e) {
            String m = String.format("resource [%s] cannot be closed,%s", resource, e.getMessage());
            final RuntimeException error = new RuntimeException(m, e);
            if (cause == null) {
                cause = error;
            } else {
                cause.addSuppressed(error);
            }
        } catch (Exception e) {
            String m = String.format("resource [%s] cannot be closed,%s", resource, e.getMessage());
            final Exception error = new Exception(m, e);
            if (cause == null) {
                cause = error;
            } else {
                cause.addSuppressed(error);
            }
        } catch (Error e) {
            if (cause == null) {
                cause = e;
            } else if (cause instanceof Error) {
                cause.addSuppressed(e);
            } else {
                final Throwable temp = cause;
                cause = e;
                cause.addSuppressed(temp);
            }
        }
        return cause;

    }

    public static TransactionSystemException txSystemInvokeError(String operation, Exception cause, @Nullable String txLabel) {
        String m = String.format("transaction[label:%s] invoke operation[%s] error, %s", txLabel, operation, cause.getMessage());
        return new TransactionSystemException(m, cause);
    }

    public static IllegalTransactionStateException transactionNoSession(@Nullable String txLabel) {
        String m = String.format("current transaction label[%s] no session.", txLabel);
        return new IllegalTransactionStateException(m);
    }

    public static CannotCreateTransactionException startTransactionError(Exception cause, @Nullable String txLabel) {
        String m = String.format("Cannot start transaction label[%s] because %s", txLabel, cause.getMessage());
        return new CannotCreateTransactionException(m, cause);
    }

    public static IllegalTransactionStateException transactionNotSuspend(@Nullable String txLabel) {
        String m = String.format("transaction label[%s] not suspend.", txLabel);
        return new IllegalTransactionStateException(m);
    }

}
