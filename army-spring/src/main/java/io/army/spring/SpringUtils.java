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
import org.springframework.transaction.*;

import java.io.Closeable;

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


    public static RuntimeException handleTransactionError(Exception cause, @Nullable String txLabel) {
        final RuntimeException error;
        if (cause instanceof TransactionException e) {
            error = e;
        } else if (cause instanceof SessionException e) {
            error = wrapSessionError(e, txLabel);
        } else {
            String m = String.format("transaction[label:%s] error, %s", txLabel, cause.getMessage());
            error = new RuntimeException(m, cause);
        }
        return error;
    }


    @Nullable
    public static Isolation toArmyIsolation(final int springIsolation) {
        final Isolation isolation;
        switch (springIsolation) {
            case TransactionDefinition.ISOLATION_REPEATABLE_READ:
                isolation = Isolation.REPEATABLE_READ;
                break;
            case TransactionDefinition.ISOLATION_READ_COMMITTED:
                isolation = Isolation.READ_COMMITTED;
                break;
            case TransactionDefinition.ISOLATION_SERIALIZABLE:
                isolation = Isolation.SERIALIZABLE;
                break;
            case TransactionDefinition.ISOLATION_READ_UNCOMMITTED:
                isolation = Isolation.READ_UNCOMMITTED;
                break;
            case TransactionDefinition.ISOLATION_DEFAULT:
                isolation = null;
                break;
            default:
                throw new IllegalArgumentException(String.format("unknown springIsolation[%s]", springIsolation));
        }
        return isolation;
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
