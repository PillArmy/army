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

import io.army.spring.ArmyTransactionObject;
import io.army.spring.SpringUtils;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import org.springframework.util.Assert;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/// # AbstractArmySyncTransactionManager
///
/// Army's abstract sync transaction manager, adapted from Spring's
/// `org.springframework.transaction.support.AbstractPlatformTransactionManager`.
///
/// ## Why this class exists
///
/// Many data access operations are **single-statement** operations: a lookup by
/// primary key, an `exists` check, a `count`. They do not need `BEGIN/COMMIT`,
/// and they do not need a transaction-level snapshot. Opening a real transaction
/// for them only adds a database round trip and holds a connection longer.
///
/// The old Army model expressed this with `Isolation.PSEUDO`: a pseudo transaction
/// bound a session without starting a database transaction. That tied
/// "no transaction" to a special isolation level.
///
/// This class expresses the same use case with standard `PROPAGATION_SUPPORTS`:
///
/// - no outer transaction: a session is created and bound, but no database
///   transaction is started;
/// - outer transaction exists: the scope participates in it as usual;
/// - scope completes: the session is unbound and closed.
///
/// So "a single read without a transaction" no longer depends on a pseudo isolation
/// level; it is plain `SUPPORTS`.
///
/// ## Differences from AbstractPlatformTransactionManager
///
/// | Dimension | Spring base class | This class |
/// | --- | --- | --- |
/// | SUPPORTS without transaction | No session; the scope runs with an empty status | Binds a support session without starting a database transaction |
/// | Nested scopes | A bound session is not suspended before a new scope | The bound session is suspended and restored around the new scope |
/// | Isolation validation | Requires equality | Requires compatibility: the existing level must be at least as strong as the requested one |
/// | SUPPORTS participation validation | Controlled by `validateExistingTransaction` | Controlled by `validateExistingTransactionForSupports`, enabled by default |
/// | Validation flags default | `validateExistingTransaction` defaults to `false`; the SUPPORTS flag does not exist | Both default to `true`; Army emphasizes transaction strictness |
/// | Support session release | Not applicable | Released when the scope completes |
///
/// ## Differences from ArmySyncLocalTransactionManager
///
/// `ArmySyncLocalTransactionManager` does not create a session for
/// `PROPAGATION_SUPPORTS` when no transaction exists; the scope runs with an empty
/// status. This class adds the support-session behavior; the concrete session
/// lifecycle is provided by `ArmySyncLocalSessionTransactionManager`.
///
/// ## Isolation compatibility
///
/// When a scope joins an existing transaction, the existing transaction's
/// isolation level and read-only flag apply to the inner scope. Validation is
/// enabled by default:
///
/// - `validateExistingTransaction` covers `REQUIRED` / `MANDATORY`, default `true`;
/// - `validateExistingTransactionForSupports` covers `SUPPORTS`, default `true`.
///
/// When enabled, a join is rejected if the existing isolation level is weaker
/// than the requested one (`READ_UNCOMMITTED < READ_COMMITTED < REPEATABLE_READ <
/// SERIALIZABLE`), if the existing level is unknown, or if a read-write definition
/// joins a read-only existing transaction.
///
/// Both flags default to `true`. This is one of the deliberate differences from
/// `AbstractPlatformTransactionManager`, whose defaults are `false`: Army
/// emphasizes transaction strictness, so an incompatible inner definition fails
/// fast instead of silently inheriting the outer transaction's isolation. Set a
/// flag to `false` only when you explicitly want the lenient Spring behavior.
///
/// ## Notes
///
/// - A `PROPAGATION_SUPPORTS` status carries no actual transaction, so
///   `TransactionSynchronizationManager.isActualTransactionActive()` stays `false`.
/// - If a previous session exists, it is suspended before a new session is created.
/// - The support session is released when the scope completes.
/// - `PROPAGATION_SUPPORTS` participation validation is controlled by
///   `validateExistingTransactionForSupports` and defaults to `true`.
///
/// ## Origin
///
/// Adapted from Spring Framework 7.1.x `AbstractPlatformTransactionManager`.
///
/// @author Juergen Hoeller
/// @author Sam Brannen
/// @see #setTransactionSynchronization
/// @see TransactionSynchronizationManager
/// @see org.springframework.transaction.jta.JtaTransactionManager
/// @since 28.03.2003
@SuppressWarnings("serial")
public abstract class AbstractArmySyncTransactionManager
        implements PlatformTransactionManager, ConfigurableTransactionManager, Serializable {

    /// Always activate transaction synchronization, even for "empty" transactions
    /// that result from PROPAGATION_SUPPORTS with no existing backend transaction.
    ///
    /// @see org.springframework.transaction.TransactionDefinition#PROPAGATION_SUPPORTS
    /// @see org.springframework.transaction.TransactionDefinition#PROPAGATION_NOT_SUPPORTED
    /// @see org.springframework.transaction.TransactionDefinition#PROPAGATION_NEVER
    public static final int SYNCHRONIZATION_ALWAYS = 0;

    /// Activate transaction synchronization only for actual transactions,
    /// that is, not for empty ones that result from PROPAGATION_SUPPORTS with
    /// no existing backend transaction.
    ///
    /// @see org.springframework.transaction.TransactionDefinition#PROPAGATION_REQUIRED
    /// @see org.springframework.transaction.TransactionDefinition#PROPAGATION_MANDATORY
    /// @see org.springframework.transaction.TransactionDefinition#PROPAGATION_REQUIRES_NEW
    public static final int SYNCHRONIZATION_ON_ACTUAL_TRANSACTION = 1;

    /// Never active transaction synchronization, not even for actual transactions.
    public static final int SYNCHRONIZATION_NEVER = 2;


    /// Map of constant names to constant values for the transaction synchronization
    /// constants defined in this class.
    static final Map<String, Integer> constants = Map.of(
            "SYNCHRONIZATION_ALWAYS", SYNCHRONIZATION_ALWAYS,
            "SYNCHRONIZATION_ON_ACTUAL_TRANSACTION", SYNCHRONIZATION_ON_ACTUAL_TRANSACTION,
            "SYNCHRONIZATION_NEVER", SYNCHRONIZATION_NEVER
    );


    protected transient Logger logger = LoggerFactory.getLogger(getClass());

    private int transactionSynchronization = SYNCHRONIZATION_ALWAYS;

    private int defaultTimeout = TransactionDefinition.TIMEOUT_DEFAULT;

    private boolean nestedTransactionAllowed = false;

    private boolean validateExistingTransaction = true;

    private boolean validateExistingTransactionForSupports = true;

    private boolean globalRollbackOnParticipationFailure = true;

    private boolean failEarlyOnGlobalRollbackOnly = false;

    private boolean rollbackOnCommitFailure = false;

    private Collection<TransactionExecutionListener> transactionExecutionListeners = new ArrayList<>();


    /// Set the transaction synchronization by the name of the corresponding constant
    /// in this class — for example, {@code "SYNCHRONIZATION_ALWAYS"}.
    ///
    /// @param constantName name of the constant
    /// @see #SYNCHRONIZATION_ALWAYS
    /// @see #SYNCHRONIZATION_ON_ACTUAL_TRANSACTION
    /// @see #SYNCHRONIZATION_NEVER
    /// @see #setTransactionSynchronization(int)
    public final void setTransactionSynchronizationName(String constantName) {
        Assert.hasText(constantName, "'constantName' must not be null or blank");
        Integer transactionSynchronization = constants.get(constantName);
        Assert.notNull(transactionSynchronization, "Only transaction synchronization constants allowed");
        this.transactionSynchronization = transactionSynchronization;
    }

    /// Set when this transaction manager should activate the thread-bound
    /// transaction synchronization support. Default is "always".
    ///
    /// Note that transaction synchronization isn't supported for
    /// multiple concurrent transactions by different transaction managers.
    /// Only one transaction manager is allowed to activate it at any time.
    ///
    /// @see #SYNCHRONIZATION_ALWAYS
    /// @see #SYNCHRONIZATION_ON_ACTUAL_TRANSACTION
    /// @see #SYNCHRONIZATION_NEVER
    /// @see TransactionSynchronizationManager
    /// @see TransactionSynchronization
    public final void setTransactionSynchronization(int transactionSynchronization) {
        this.transactionSynchronization = transactionSynchronization;
    }

    /// Return if this transaction manager should activate the thread-bound
    /// transaction synchronization support.
    public final int getTransactionSynchronization() {
        return this.transactionSynchronization;
    }

    /// Specify the default timeout that this transaction manager should apply
    /// if there is no timeout specified at the transaction level, in seconds.
    ///
    /// Default is the underlying transaction infrastructure's default timeout,
    /// for example, typically 30 seconds in case of a JTA provider, indicated by the
    /// {@code TransactionDefinition.TIMEOUT_DEFAULT} value.
    ///
    /// @see org.springframework.transaction.TransactionDefinition#TIMEOUT_DEFAULT
    public final void setDefaultTimeout(int defaultTimeout) {
        if (defaultTimeout < TransactionDefinition.TIMEOUT_DEFAULT) {
            final String m;
            m = "Invalid default timeout";
            throw new InvalidTimeoutException(m, defaultTimeout);
        }
        this.defaultTimeout = defaultTimeout;
    }

    /// Return the default timeout that this transaction manager should apply
    /// if there is no timeout specified at the transaction level, in seconds.
    ///
    /// Returns {@code TransactionDefinition.TIMEOUT_DEFAULT} to indicate
    /// the underlying transaction infrastructure's default timeout.
    public final int getDefaultTimeout() {
        return this.defaultTimeout;
    }

    /// Set whether nested transactions are allowed. Default is "false".
    ///
    /// Typically initialized with an appropriate default by the
    /// concrete transaction manager subclass.
    public final void setNestedTransactionAllowed(boolean nestedTransactionAllowed) {
        this.nestedTransactionAllowed = nestedTransactionAllowed;
    }

    /// Return whether nested transactions are allowed.
    public final boolean isNestedTransactionAllowed() {
        return this.nestedTransactionAllowed;
    }

    /// Set whether existing transactions should be validated before participating
    /// in them.
    ///
    /// When participating in an existing transaction (for example, with
    /// PROPAGATION_REQUIRED or PROPAGATION_MANDATORY encountering an existing
    /// transaction), this outer transaction's characteristics will apply even
    /// to the inner transaction scope. Validation will detect incompatible
    /// isolation level and read-only settings on the inner transaction definition
    /// and reject participation accordingly through throwing a corresponding exception.
    ///
    /// `PROPAGATION_SUPPORTS` uses {@link #setValidateExistingTransactionForSupports}
    /// instead.
    ///
    /// Default is `true`: an incompatible inner transaction definition is rejected.
    /// This differs from `AbstractPlatformTransactionManager`, whose default is
    /// `false`; Army emphasizes transaction strictness. Set this flag to `false`
    /// only when you explicitly want the lenient Spring behavior.
    ///
    /// @since 2.5.1
    public final void setValidateExistingTransaction(boolean validateExistingTransaction) {
        this.validateExistingTransaction = validateExistingTransaction;
    }

    /// Return whether existing transactions should be validated before participating
    /// in them.
    ///
    /// @since 2.5.1
    public final boolean isValidateExistingTransaction() {
        return this.validateExistingTransaction;
    }

    /// Set whether to validate an existing transaction when participating with
    /// `PROPAGATION_SUPPORTS`.
    ///
    /// When enabled, `PROPAGATION_SUPPORTS` applies the same isolation level and
    /// read-only compatibility checks as `PROPAGATION_REQUIRED`.
    ///
    /// Default is `true`: `PROPAGATION_SUPPORTS` applies the same validation as
    /// `PROPAGATION_REQUIRED`. This differs from
    /// `AbstractPlatformTransactionManager`, whose default is `false`; Army
    /// emphasizes transaction strictness. Set this flag to `false` only when you
    /// explicitly want the lenient Spring behavior.
    ///
    /// This flag is independent of {@link #setValidateExistingTransaction}.
    ///
    /// @see #setValidateExistingTransaction
    /// @since 0.6.8
    public final void setValidateExistingTransactionForSupports(boolean validateExistingTransactionForSupports) {
        this.validateExistingTransactionForSupports = validateExistingTransactionForSupports;
    }

    /// Return whether to validate an existing transaction when participating with
    /// `PROPAGATION_SUPPORTS`.
    ///
    /// @see #setValidateExistingTransactionForSupports
    /// @since 0.6.8
    public final boolean isValidateExistingTransactionForSupports() {
        return this.validateExistingTransactionForSupports;
    }

    /// Set whether to globally mark an existing transaction as rollback-only
    /// after a participating transaction failed.
    ///
    /// Default is "true": If a participating transaction (for example, with
    /// PROPAGATION_REQUIRED or PROPAGATION_SUPPORTS encountering an existing
    /// transaction) fails, the transaction will be globally marked as rollback-only.
    /// The only possible outcome of such a transaction is a rollback: The
    /// transaction originator *cannot* make the transaction commit anymore.
    ///
    /// Switch this to "false" to let the transaction originator make the rollback
    /// decision. If a participating transaction fails with an exception, the caller
    /// can still decide to continue with a different path within the transaction.
    /// However, note that this will only work as long as all participating resources
    /// are capable of continuing towards a transaction commit even after a data access
    /// failure: This is generally not the case for a Hibernate Session, for example;
    /// neither is it for a sequence of JDBC insert/update/delete operations.
    ///
    /// **Note:** This flag only applies to an explicit rollback attempt for a
    /// subtransaction, typically caused by an exception thrown by a data access operation
    /// (where TransactionInterceptor will trigger a {@code PlatformTransactionManager.rollback()}
    /// call according to a rollback rule). If the flag is off, the caller can handle the exception
    /// and decide on a rollback, independent of the rollback rules of the subtransaction.
    /// This flag does, however, *not* apply to explicit {@code setRollbackOnly}
    /// calls on a {@code TransactionStatus}, which will always cause an eventual
    /// global rollback (as it might not throw an exception after the rollback-only call).
    ///
    /// The recommended solution for handling failure of a subtransaction
    /// is a "nested transaction", where the global transaction can be rolled
    /// back to a savepoint taken at the beginning of the subtransaction.
    /// PROPAGATION_NESTED provides exactly those semantics; however, it will
    /// only work when nested transaction support is available. This is the case
    /// with DataSourceTransactionManager, but not with JtaTransactionManager.
    ///
    /// @see #setNestedTransactionAllowed
    /// @see org.springframework.transaction.jta.JtaTransactionManager
    public final void setGlobalRollbackOnParticipationFailure(boolean globalRollbackOnParticipationFailure) {
        this.globalRollbackOnParticipationFailure = globalRollbackOnParticipationFailure;
    }

    /// Return whether to globally mark an existing transaction as rollback-only
    /// after a participating transaction failed.
    public final boolean isGlobalRollbackOnParticipationFailure() {
        return this.globalRollbackOnParticipationFailure;
    }

    /// Set whether to fail early in case of the transaction being globally marked
    /// as rollback-only.
    ///
    /// Default is "false", only causing an UnexpectedRollbackException at the
    /// outermost transaction boundary. Switch this flag on to cause an
    /// UnexpectedRollbackException as early as the global rollback-only marker
    /// has been first detected, even from within an inner transaction boundary.
    ///
    /// Note that the fail-early behavior for global
    /// rollback-only markers has been unified: All transaction managers will by
    /// default only cause UnexpectedRollbackException at the outermost transaction
    /// boundary. This allows, for example, to continue unit tests even after an
    /// operation failed and the transaction will never be completed. All transaction
    /// managers will only fail earlier if this flag has explicitly been set to "true".
    ///
    /// @see org.springframework.transaction.UnexpectedRollbackException
    /// @since 2.0
    public final void setFailEarlyOnGlobalRollbackOnly(boolean failEarlyOnGlobalRollbackOnly) {
        this.failEarlyOnGlobalRollbackOnly = failEarlyOnGlobalRollbackOnly;
    }

    /// Return whether to fail early in case of the transaction being globally marked
    /// as rollback-only.
    ///
    /// @since 2.0
    public final boolean isFailEarlyOnGlobalRollbackOnly() {
        return this.failEarlyOnGlobalRollbackOnly;
    }

    /// Set whether {@code doRollback} should be performed on failure of the
    /// {@code doCommit} call. Typically not necessary and thus to be avoided,
    /// as it can potentially override the commit exception with a subsequent
    /// rollback exception.
    ///
    /// Default is "false".
    ///
    /// @see #doCommit
    /// @see #doRollback
    public final void setRollbackOnCommitFailure(boolean rollbackOnCommitFailure) {
        this.rollbackOnCommitFailure = rollbackOnCommitFailure;
    }

    /// Return whether {@code doRollback} should be performed on failure of the
    /// {@code doCommit} call.
    public final boolean isRollbackOnCommitFailure() {
        return this.rollbackOnCommitFailure;
    }

    @Override
    public final void setTransactionExecutionListeners(Collection<TransactionExecutionListener> listeners) {
        this.transactionExecutionListeners = listeners;
    }

    @Override
    public final Collection<TransactionExecutionListener> getTransactionExecutionListeners() {
        return this.transactionExecutionListeners;
    }


    //---------------------------------------------------------------------
    // Implementation of PlatformTransactionManager
    //---------------------------------------------------------------------

    /// This implementation handles propagation behavior. Delegates to
    /// {@code doGetTransaction}, {@code isExistingTransaction},
    /// {@code doGetSessionForPropagationSupport} and {@code doBegin}.
    ///
    /// The propagation behavior is resolved exactly once and dispatched through
    /// a {@code switch} statement.
    ///
    /// @see #doGetTransaction(TransactionDefinition)
    /// @see #isExistingTransaction
    /// @see #doGetSessionForPropagationSupport(Object, TransactionDefinition)
    /// @see #doBegin
    @Override
    public final TransactionStatus getTransaction(@Nullable TransactionDefinition definition)
            throws TransactionException {

        // Use defaults if no transaction definition given.
        final TransactionDefinition def;
        def = (definition != null ? definition : TransactionDefinition.withDefaults());

        // Resolve the propagation behavior exactly once for this invocation.
        final int propagationBehavior;
        propagationBehavior = def.getPropagationBehavior();

        final Object transaction;
        transaction = doGetTransaction(def);

        final boolean debugEnabled;
        debugEnabled = logger.isDebugEnabled();

        if (isExistingTransaction(transaction)) {
            // Existing transaction found -> dispatch by propagation behavior.
            return handleExistingTransaction(def, transaction, debugEnabled, propagationBehavior);
        }

        // Check definition settings for new transaction.
        if (def.getTimeout() < TransactionDefinition.TIMEOUT_DEFAULT) {
            final String m;
            m = "Invalid transaction timeout";
            throw new InvalidTimeoutException(m, def.getTimeout());
        }

        // No existing transaction found -> dispatch by propagation behavior.
        final TransactionStatus status;
        switch (propagationBehavior) {
            case TransactionDefinition.PROPAGATION_MANDATORY: {
                final String m;
                m = String.format("No existing transaction found for transaction marked with propagation 'mandatory', transaction name %s", def.getName());
                throw new IllegalTransactionStateException(m);
            }
            case TransactionDefinition.PROPAGATION_REQUIRED:
            case TransactionDefinition.PROPAGATION_REQUIRES_NEW:
            case TransactionDefinition.PROPAGATION_NESTED: {
                final SuspendedResourcesHolder suspendedResources;
                suspendedResources = suspendIfNeeded(transaction);
                if (debugEnabled) {
                    logger.debug("Creating new transaction with name [{}]: {}", def.getName(), def);
                }
                try {
                    status = startTransaction(def, transaction, false, debugEnabled, suspendedResources);
                } catch (RuntimeException | Error ex) {
                    cleanupAfterBeginFailure(transaction, suspendedResources, ex);
                    throw ex;
                }
            }
            break;
            case TransactionDefinition.PROPAGATION_SUPPORTS: {
                final SuspendedResourcesHolder suspendedResources;
                suspendedResources = suspendIfNeeded(transaction);
                try {
                    doGetSessionForPropagationSupport(transaction, def);
                    final boolean newSynchronization;
                    newSynchronization = (getTransactionSynchronization() == SYNCHRONIZATION_ALWAYS);
                    status = prepareSupportTransactionStatus(def, transaction, newSynchronization,
                            debugEnabled, suspendedResources);
                } catch (RuntimeException | Error ex) {
                    cleanupAfterBeginFailure(transaction, suspendedResources, ex);
                    throw ex;
                }
            }
            break;
            case TransactionDefinition.PROPAGATION_NOT_SUPPORTED:
            case TransactionDefinition.PROPAGATION_NEVER: {
                // Create "empty" transaction: no actual transaction, but potentially synchronization.
                if (def.getIsolationLevel() != TransactionDefinition.ISOLATION_DEFAULT
                        && logger.isWarnEnabled()) {
                    logger.warn("Custom isolation level specified but no actual transaction initiated; isolation level will effectively be ignored: {}", def);
                }
                final boolean newSynchronization;
                newSynchronization = (getTransactionSynchronization() == SYNCHRONIZATION_ALWAYS);
                status = prepareTransactionStatus(def, null, true, newSynchronization, debugEnabled, null);
            }
            break;
            default: {
                final String m;
                m = String.format("Unknown propagation behavior: %s, transaction name %s", propagationBehavior, def.getName());
                throw new IllegalArgumentException(m);
            }
        }
        return status;
    }

    /// Create a TransactionStatus for an existing transaction.
    ///
    /// The propagation behavior has already been resolved by
    /// {@link #getTransaction(TransactionDefinition)} and is dispatched through
    /// a {@code switch} statement here.
    private TransactionStatus handleExistingTransaction(
            TransactionDefinition definition, Object transaction, boolean debugEnabled, int propagationBehavior)
            throws TransactionException {

        final TransactionStatus status;
        switch (propagationBehavior) {
            case TransactionDefinition.PROPAGATION_NEVER: {
                final String m;
                m = String.format("Existing transaction found for transaction marked with propagation 'never', transaction name %s", definition.getName());
                throw new IllegalTransactionStateException(m);
            }
            case TransactionDefinition.PROPAGATION_NOT_SUPPORTED: {
                if (debugEnabled) {
                    logger.debug("Suspending current transaction for transaction {}", definition.getName());
                }
                final Object suspendedResources;
                suspendedResources = suspend(transaction);
                final boolean newSynchronization;
                newSynchronization = (getTransactionSynchronization() == SYNCHRONIZATION_ALWAYS);
                status = prepareTransactionStatus(
                        definition, null, false, newSynchronization, debugEnabled, suspendedResources);
            }
            break;
            case TransactionDefinition.PROPAGATION_REQUIRES_NEW: {
                if (debugEnabled) {
                    logger.debug("Suspending current transaction, creating new transaction with name [{}]",
                            definition.getName());
                }
                final SuspendedResourcesHolder suspendedResources;
                suspendedResources = suspend(transaction);
                try {
                    status = startTransaction(definition, transaction, false, debugEnabled, suspendedResources);
                } catch (RuntimeException | Error beginEx) {
                    resumeAfterBeginException(transaction, suspendedResources, beginEx);
                    throw beginEx;
                }
            }
            break;
            case TransactionDefinition.PROPAGATION_NESTED: {
                if (!isNestedTransactionAllowed()) {
                    final String m;
                    m = String.format("Transaction manager does not allow nested transactions by default - %s, transaction name %s",
                            "specify 'nestedTransactionAllowed' property with value 'true'", definition.getName());
                    throw new NestedTransactionNotSupportedException(m);
                }
                if (debugEnabled) {
                    logger.debug("Creating nested transaction with name [{}]", definition.getName());
                }
                if (useSavepointForNestedTransaction()) {
                    // Create savepoint within existing Spring-managed transaction,
                    // through the SavepointManager API implemented by TransactionStatus.
                    // Usually uses JDBC savepoints. Never activates Spring synchronization.
                    final DefaultTransactionStatus nestedStatus;
                    nestedStatus = newTransactionStatus(
                            definition, transaction, false, false, true, debugEnabled, null);
                    this.transactionExecutionListeners.forEach(listener -> listener.beforeBegin(nestedStatus));
                    try {
                        nestedStatus.createAndHoldSavepoint();
                    } catch (RuntimeException | Error ex) {
                        this.transactionExecutionListeners.forEach(listener -> listener.afterBegin(nestedStatus, ex));
                        throw ex;
                    }
                    this.transactionExecutionListeners.forEach(listener -> listener.afterBegin(nestedStatus, null));
                    status = nestedStatus;
                } else {
                    // Nested transaction through nested begin and commit/rollback calls.
                    // Usually only for JTA: Spring synchronization might get activated here
                    // in case of a pre-existing JTA transaction.
                    status = startTransaction(definition, transaction, true, debugEnabled, null);
                }
            }
            break;
            case TransactionDefinition.PROPAGATION_SUPPORTS: {
                if (debugEnabled) {
                    logger.debug("Participating in existing transaction with propagation 'supports', transaction name {}", definition.getName());
                }
                if (isValidateExistingTransactionForSupports()) {
                    validateExistingTransaction(definition, transaction);
                }
                final boolean newSynchronization;
                newSynchronization = (getTransactionSynchronization() != SYNCHRONIZATION_NEVER);
                status = prepareTransactionStatus(
                        definition, transaction, false, newSynchronization, debugEnabled, null);
            }
            break;
            case TransactionDefinition.PROPAGATION_REQUIRED:
            case TransactionDefinition.PROPAGATION_MANDATORY: {
                // Regular participation in an existing transaction.
                if (debugEnabled) {
                    logger.debug("Participating in existing transaction,transaction name {}", definition.getName());
                }
                if (isValidateExistingTransaction()) {
                    validateExistingTransaction(definition, transaction);
                }
                final boolean newSynchronization;
                newSynchronization = (getTransactionSynchronization() != SYNCHRONIZATION_NEVER);
                status = prepareTransactionStatus(
                        definition, transaction, false, newSynchronization, debugEnabled, null);
            }
            break;
            default: {
                final String m;
                m = String.format("Unknown propagation behavior: %s, transaction name %s", propagationBehavior, definition.getName());
                throw new IllegalArgumentException(m);
            }
        }
        return status;
    }

    /// Validate that the requested transaction definition is compatible with the
    /// existing transaction.
    ///
    /// Isolation levels are ordered from weakest to strongest
    /// ({@code READ_UNCOMMITTED < READ_COMMITTED < REPEATABLE_READ < SERIALIZABLE}).
    /// An existing transaction running at a level at least as strong as the requested
    /// level is considered compatible. If the existing transaction does not declare an
    /// isolation level, it cannot be validated and is treated as incompatible.
    ///
    /// A read-write transaction definition cannot participate in a read-only
    /// existing transaction.
    private void validateExistingTransaction(TransactionDefinition definition, Object transaction) {
        final int requestedIsolationLevel;
        requestedIsolationLevel = definition.getIsolationLevel();

        final boolean currentReadOnly;
        currentReadOnly = TransactionSynchronizationManager.isCurrentTransactionReadOnly();

        Integer currentIsolationLevel;
        currentIsolationLevel = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();

        final Integer springIsolationLevelFromArmy;
        if (currentIsolationLevel != null) {
            springIsolationLevelFromArmy = null;
        } else if (transaction instanceof ArmyTransactionObject ato) {
            springIsolationLevelFromArmy = ato.getSpringIsolationLevel();
        } else {
            springIsolationLevelFromArmy = null;
        }

        if (currentIsolationLevel == null) {
            currentIsolationLevel = springIsolationLevelFromArmy;
        }

        if (!definition.isReadOnly() && currentReadOnly) {
            throw transactionNotIncomplete(definition, currentReadOnly, currentIsolationLevel);
        }

        if (requestedIsolationLevel != TransactionDefinition.ISOLATION_DEFAULT) {

            if (currentIsolationLevel == null || currentIsolationLevel < requestedIsolationLevel) {
                throw transactionNotIncomplete(definition, currentReadOnly, currentIsolationLevel);
            }
        }


    }


    /// Return the name of the given Spring isolation level.
    private static String isolationLevelName(final int isolationLevel) {
        final String name;
        switch (isolationLevel) {
            case TransactionDefinition.ISOLATION_READ_UNCOMMITTED:
                name = Isolation.READ_UNCOMMITTED.name();
                break;
            case TransactionDefinition.ISOLATION_READ_COMMITTED:
                name = Isolation.READ_COMMITTED.name();
                break;
            case TransactionDefinition.ISOLATION_REPEATABLE_READ:
                name = Isolation.REPEATABLE_READ.name();
                break;
            case TransactionDefinition.ISOLATION_SERIALIZABLE:
                name = Isolation.SERIALIZABLE.name();
                break;
            case TransactionDefinition.ISOLATION_DEFAULT:
                name = Isolation.DEFAULT.name();
                break;
            default: {
                final String m;
                m = String.format("Unknown isolation level: %s", isolationLevel);
                throw new IllegalArgumentException(m);
            }
        }
        return name;
    }

    /// Start a new transaction.
    private TransactionStatus startTransaction(TransactionDefinition definition, Object transaction,
                                               boolean nested, boolean debugEnabled, @Nullable SuspendedResourcesHolder suspendedResources) {

        boolean newSynchronization = (getTransactionSynchronization() != SYNCHRONIZATION_NEVER);
        DefaultTransactionStatus status = newTransactionStatus(
                definition, transaction, true, newSynchronization, nested, debugEnabled, suspendedResources);
        this.transactionExecutionListeners.forEach(listener -> listener.beforeBegin(status));
        try {
            doBegin(transaction, definition);
        } catch (RuntimeException | Error ex) {
            this.transactionExecutionListeners.forEach(listener -> listener.afterBegin(status, ex));
            throw ex;
        }
        prepareSynchronization(status, definition);
        this.transactionExecutionListeners.forEach(listener -> listener.afterBegin(status, null));
        return status;
    }

    /// Create a new TransactionStatus for the given arguments,
    /// also initializing transaction synchronization as appropriate.
    ///
    /// @see #newTransactionStatus
    /// @see #prepareTransactionStatus
    private DefaultTransactionStatus prepareTransactionStatus(
            TransactionDefinition definition, @Nullable Object transaction, boolean newTransaction,
            boolean newSynchronization, boolean debug, @Nullable Object suspendedResources) {

        DefaultTransactionStatus status = newTransactionStatus(
                definition, transaction, newTransaction, newSynchronization, false, debug, suspendedResources);
        prepareSynchronization(status, definition);
        return status;
    }

    /// Create a TransactionStatus for a {@code PROPAGATION_SUPPORTS} scope that has
    /// no existing transaction but holds a support session.
    ///
    /// The status carries no actual transaction ({@code transaction == null}) so that
    /// {@link TransactionSynchronizationManager#isActualTransactionActive()} stays
    /// {@code false}. The support resource is the transaction object returned by
    /// {@link #doGetTransaction(TransactionDefinition)}; {@link #doGetSessionForPropagationSupport}
    /// attaches the new session to it, and it is released through
    /// {@link #doCleanupAfterCompletion(Object)} when the scope completes.
    private DefaultTransactionStatus prepareSupportTransactionStatus(
            TransactionDefinition definition, @Nullable Object supportResource, boolean newSynchronization,
            boolean debug, @Nullable Object suspendedResources) {

        final boolean actualNewSynchronization;
        actualNewSynchronization = newSynchronization
                && !TransactionSynchronizationManager.isSynchronizationActive();

        final DefaultTransactionStatus status;
        status = new SupportTransactionStatus(definition, null, false, actualNewSynchronization,
                false, debug, suspendedResources, supportResource);
        prepareSynchronization(status, definition);
        return status;
    }

    /// Create a TransactionStatus instance for the given arguments.
    private DefaultTransactionStatus newTransactionStatus(
            TransactionDefinition definition, @Nullable Object transaction, boolean newTransaction,
            boolean newSynchronization, boolean nested, boolean debug, @Nullable Object suspendedResources) {

        boolean actualNewSynchronization = newSynchronization &&
                !TransactionSynchronizationManager.isSynchronizationActive();
        return new DefaultTransactionStatus(definition.getName(), transaction, newTransaction,
                actualNewSynchronization, nested, definition.isReadOnly(), debug, suspendedResources);
    }

    /// Initialize transaction synchronization as appropriate.
    protected void prepareSynchronization(DefaultTransactionStatus status, TransactionDefinition definition) {
        if (status.isNewSynchronization()) {
            TransactionSynchronizationManager.setActualTransactionActive(status.hasTransaction());
            TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                    definition.getIsolationLevel() != TransactionDefinition.ISOLATION_DEFAULT ?
                            definition.getIsolationLevel() : null);
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(definition.isReadOnly());
            TransactionSynchronizationManager.setCurrentTransactionName(definition.getName());
            TransactionSynchronizationManager.initSynchronization();
        }
    }

    /// Determine the actual timeout to use for the given definition.
    /// Will fall back to this manager's default timeout if the
    /// transaction definition doesn't specify a non-default value.
    ///
    /// @param definition the transaction definition
    /// @return the actual timeout to use
    /// @see org.springframework.transaction.TransactionDefinition#getTimeout()
    /// @see #setDefaultTimeout
    protected int determineTimeout(TransactionDefinition definition) {
        if (definition.getTimeout() != TransactionDefinition.TIMEOUT_DEFAULT) {
            return definition.getTimeout();
        }
        return getDefaultTimeout();
    }


    /// Suspend the current resources for a scope that has no existing transaction.
    ///
    /// Calls `suspend(transaction)` only when `isNeedSuspend(transaction)` reports a
    /// resource to suspend; otherwise calls `suspend(null)` to suspend synchronization
    /// resources only.
    private @Nullable SuspendedResourcesHolder suspendIfNeeded(Object transaction) throws TransactionException {
        final SuspendedResourcesHolder suspendedResources;
        if (isNeedSuspend(transaction)) {
            suspendedResources = suspend(transaction);
        } else {
            suspendedResources = suspend(null);
        }
        return suspendedResources;
    }

    /// Suspend the given transaction. Suspends transaction synchronization first,
    /// then delegates to the {@code doSuspend} template method.
    ///
    /// @param transaction the current transaction object
    /// (or {@code null} to just suspend active synchronizations, if any)
    /// @return an object that holds suspended resources
    /// (or {@code null} if neither transaction nor synchronization active)
    /// @see #doSuspend
    /// @see #resume
    protected final @Nullable SuspendedResourcesHolder suspend(@Nullable Object transaction) throws TransactionException {
        final SuspendedResourcesHolder resourcesHolder;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            List<TransactionSynchronization> suspendedSynchronizations = doSuspendSynchronization();
            try {
                Object suspendedResources = null;
                if (transaction != null) {
                    suspendedResources = doSuspend(transaction);
                }
                String name = TransactionSynchronizationManager.getCurrentTransactionName();
                TransactionSynchronizationManager.setCurrentTransactionName(null);
                boolean readOnly = TransactionSynchronizationManager.isCurrentTransactionReadOnly();
                TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
                Integer isolationLevel = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
                TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(null);
                boolean wasActive = TransactionSynchronizationManager.isActualTransactionActive();
                TransactionSynchronizationManager.setActualTransactionActive(false);
                resourcesHolder = new SuspendedResourcesHolder(
                        suspendedResources, suspendedSynchronizations, name, readOnly, isolationLevel, wasActive);
            } catch (RuntimeException | Error ex) {
                // doSuspend failed - original transaction is still active...
                doResumeSynchronization(suspendedSynchronizations);
                throw ex;
            }
        } else if (transaction != null) {
            // Transaction active but no synchronization active.
            Object suspendedResources = doSuspend(transaction);
            resourcesHolder = new SuspendedResourcesHolder(suspendedResources);
        } else {
            // Neither transaction nor synchronization active.
            resourcesHolder = null;
        }
        return resourcesHolder;
    }

    /// Resume the given transaction. Delegates to the {@code doResume}
    /// template method first, then resuming transaction synchronization.
    ///
    /// @param transaction     the current transaction object
    /// @param resourcesHolder the object that holds suspended resources,
    /// as returned by {@code suspend} (or {@code null} to just
    /// resume synchronizations, if any)
    /// @see #doResume
    /// @see #suspend
    protected final void resume(@Nullable Object transaction, @Nullable SuspendedResourcesHolder resourcesHolder)
            throws TransactionException {

        if (resourcesHolder != null) {
            Object suspendedResources = resourcesHolder.suspendedResources;
            if (suspendedResources != null) {
                doResume(transaction, suspendedResources);
            }
            List<TransactionSynchronization> suspendedSynchronizations = resourcesHolder.suspendedSynchronizations;
            if (suspendedSynchronizations != null) {
                TransactionSynchronizationManager.setActualTransactionActive(resourcesHolder.wasActive);
                TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(resourcesHolder.isolationLevel);
                TransactionSynchronizationManager.setCurrentTransactionReadOnly(resourcesHolder.readOnly);
                TransactionSynchronizationManager.setCurrentTransactionName(resourcesHolder.name);
                doResumeSynchronization(suspendedSynchronizations);
            }
        }
    }

    /// Clean up a failed begin attempt and restore the suspended resources.
    ///
    /// The failed attempt may have bound a session to the transaction object.
    /// It is released through `doCleanupAfterCompletion` before the suspended
    /// resources are resumed. Cleanup failures are attached to `cause` as
    /// suppressed exceptions.
    private void cleanupAfterBeginFailure(final Object transaction,
                                          final @Nullable SuspendedResourcesHolder suspendedResources, final Throwable cause) {
        try {
            doCleanupAfterCompletion(transaction);
        } catch (RuntimeException | Error cleanupEx) {
            cause.addSuppressed(cleanupEx);
        }
        resume(transaction, suspendedResources);
    }

    /// Resume outer transaction after inner transaction begin failed.
    private void resumeAfterBeginException(
            Object transaction, @Nullable SuspendedResourcesHolder suspendedResources, Throwable beginEx) {

        try {
            cleanupAfterBeginFailure(transaction, suspendedResources, beginEx);
        } catch (RuntimeException | Error resumeEx) {
            final String m;
            m = "Inner transaction begin exception overridden by outer transaction resume exception";
            logger.error(m, beginEx);
            throw resumeEx;
        }
    }

    /// Suspend all current synchronizations and deactivate transaction
    /// synchronization for the current thread.
    ///
    /// @return the List of suspended TransactionSynchronization objects
    private List<TransactionSynchronization> doSuspendSynchronization() {
        List<TransactionSynchronization> suspendedSynchronizations =
                TransactionSynchronizationManager.getSynchronizations();
        for (TransactionSynchronization synchronization : suspendedSynchronizations) {
            synchronization.suspend();
        }
        TransactionSynchronizationManager.clearSynchronization();
        return suspendedSynchronizations;
    }

    /// Reactivate transaction synchronization for the current thread
    /// and resume all given synchronizations.
    ///
    /// @param suspendedSynchronizations a List of TransactionSynchronization objects
    private void doResumeSynchronization(List<TransactionSynchronization> suspendedSynchronizations) {
        TransactionSynchronizationManager.initSynchronization();
        for (TransactionSynchronization synchronization : suspendedSynchronizations) {
            synchronization.resume();
            TransactionSynchronizationManager.registerSynchronization(synchronization);
        }
    }


    /// This implementation of commit handles participating in existing
    /// transactions and programmatic rollback requests.
    /// Delegates to {@code isRollbackOnly}, {@code doCommit}
    /// and {@code rollback}.
    ///
    /// @see org.springframework.transaction.TransactionStatus#isRollbackOnly()
    /// @see #doCommit
    /// @see #rollback
    @Override
    public final void commit(TransactionStatus status) throws TransactionException {
        if (status.isCompleted()) {
            final String m;
            m = "Transaction is already completed - do not call commit or rollback more than once per transaction";
            throw new IllegalTransactionStateException(m);
        }

        DefaultTransactionStatus defStatus = (DefaultTransactionStatus) status;
        if (defStatus.isLocalRollbackOnly()) {
            if (defStatus.isDebug()) {
                logger.debug("Transactional code has requested rollback");
            }
            processRollback(defStatus, false);
            return;
        }

        if (!shouldCommitOnGlobalRollbackOnly() && defStatus.isGlobalRollbackOnly()) {
            if (defStatus.isDebug()) {
                logger.debug("Global transaction is marked as rollback-only but transactional code requested commit");
            }
            processRollback(defStatus, true);
            return;
        }

        processCommit(defStatus);
    }

    /// Process an actual commit.
    /// Rollback-only flags have already been checked and applied.
    ///
    /// @param status object representing the transaction
    /// @throws TransactionException in case of commit failure
    private void processCommit(DefaultTransactionStatus status) throws TransactionException {
        try {
            boolean beforeCompletionInvoked = false;
            boolean commitListenerInvoked = false;

            try {
                boolean unexpectedRollback = false;
                prepareForCommit(status);
                triggerBeforeCommit(status);
                triggerBeforeCompletion(status);
                beforeCompletionInvoked = true;

                if (status.hasSavepoint()) {
                    if (status.isDebug()) {
                        logger.debug("Releasing transaction savepoint");
                    }
                    unexpectedRollback = status.isGlobalRollbackOnly();
                    this.transactionExecutionListeners.forEach(listener -> listener.beforeCommit(status));
                    commitListenerInvoked = true;
                    status.releaseHeldSavepoint();
                } else if (status.isNewTransaction()) {
                    if (status.isDebug()) {
                        logger.debug("Initiating transaction commit");
                    }
                    unexpectedRollback = status.isGlobalRollbackOnly();
                    this.transactionExecutionListeners.forEach(listener -> listener.beforeCommit(status));
                    commitListenerInvoked = true;
                    doCommit(status);
                } else if (isFailEarlyOnGlobalRollbackOnly()) {
                    unexpectedRollback = status.isGlobalRollbackOnly();
                }

                // Throw UnexpectedRollbackException if we have a global rollback-only
                // marker but still didn't get a corresponding exception from commit.
                if (unexpectedRollback) {
                    final String m;
                    m = "Transaction silently rolled back because it has been marked as rollback-only";
                    throw new UnexpectedRollbackException(m);
                }
            } catch (UnexpectedRollbackException ex) {
                triggerAfterCompletion(status, TransactionSynchronization.STATUS_ROLLED_BACK);
                this.transactionExecutionListeners.forEach(listener -> listener.afterRollback(status, null));
                throw ex;
            } catch (TransactionException ex) {
                if (isRollbackOnCommitFailure()) {
                    doRollbackOnCommitException(status, ex);
                } else {
                    triggerAfterCompletion(status, TransactionSynchronization.STATUS_UNKNOWN);
                    if (commitListenerInvoked) {
                        this.transactionExecutionListeners.forEach(listener -> listener.afterCommit(status, ex));
                    }
                }
                throw ex;
            } catch (RuntimeException | Error ex) {
                if (!beforeCompletionInvoked) {
                    triggerBeforeCompletion(status);
                }
                doRollbackOnCommitException(status, ex);
                throw ex;
            }

            // Trigger afterCommit callbacks, with an exception thrown there
            // propagated to callers but the transaction still considered as committed.
            try {
                triggerAfterCommit(status);
            } finally {
                triggerAfterCompletion(status, TransactionSynchronization.STATUS_COMMITTED);
                if (commitListenerInvoked) {
                    this.transactionExecutionListeners.forEach(listener -> listener.afterCommit(status, null));
                }
            }

        } finally {
            cleanupAfterCompletion(status);
        }
    }

    /// This implementation of rollback handles participating in existing
    /// transactions. Delegates to {@code doRollback} and
    /// {@code doSetRollbackOnly}.
    ///
    /// @see #doRollback
    /// @see #doSetRollbackOnly
    @Override
    public final void rollback(TransactionStatus status) throws TransactionException {
        if (status.isCompleted()) {
            final String m;
            m = "Transaction is already completed - do not call commit or rollback more than once per transaction";
            throw new IllegalTransactionStateException(m);
        }

        DefaultTransactionStatus defStatus = (DefaultTransactionStatus) status;
        processRollback(defStatus, false);
    }

    /// Process an actual rollback.
    /// The completed flag has already been checked.
    ///
    /// @param status object representing the transaction
    /// @throws TransactionException in case of rollback failure
    private void processRollback(DefaultTransactionStatus status, boolean unexpected) {
        try {
            boolean unexpectedRollback = unexpected;
            boolean rollbackListenerInvoked = false;

            try {
                triggerBeforeCompletion(status);

                if (status.hasSavepoint()) {
                    if (status.isDebug()) {
                        logger.debug("Rolling back transaction to savepoint");
                    }
                    this.transactionExecutionListeners.forEach(listener -> listener.beforeRollback(status));
                    rollbackListenerInvoked = true;
                    status.rollbackToHeldSavepoint();
                } else if (status.isNewTransaction()) {
                    if (status.isDebug()) {
                        logger.debug("Initiating transaction rollback");
                    }
                    this.transactionExecutionListeners.forEach(listener -> listener.beforeRollback(status));
                    rollbackListenerInvoked = true;
                    doRollback(status);
                } else {
                    // Participating in larger transaction
                    if (status.hasTransaction()) {
                        if (status.isLocalRollbackOnly() || isGlobalRollbackOnParticipationFailure()) {
                            if (status.isDebug()) {
                                logger.debug("Participating transaction failed - marking existing transaction as rollback-only");
                            }
                            doSetRollbackOnly(status);
                        } else {
                            if (status.isDebug()) {
                                logger.debug("Participating transaction failed - letting transaction originator decide on rollback");
                            }
                        }
                    } else {
                        logger.debug("Should roll back transaction but cannot - no transaction available");
                    }
                    // Unexpected rollback only matters here if we're asked to fail early
                    if (!isFailEarlyOnGlobalRollbackOnly()) {
                        unexpectedRollback = false;
                    }
                }
            } catch (RuntimeException | Error ex) {
                triggerAfterCompletion(status, TransactionSynchronization.STATUS_UNKNOWN);
                if (rollbackListenerInvoked) {
                    this.transactionExecutionListeners.forEach(listener -> listener.afterRollback(status, ex));
                }
                throw ex;
            }

            triggerAfterCompletion(status, TransactionSynchronization.STATUS_ROLLED_BACK);
            if (rollbackListenerInvoked) {
                this.transactionExecutionListeners.forEach(listener -> listener.afterRollback(status, null));
            }

            // Raise UnexpectedRollbackException if we had a global rollback-only marker
            if (unexpectedRollback) {
                final String m;
                m = "Transaction rolled back because it has been marked as rollback-only";
                throw new UnexpectedRollbackException(m);
            }
        } finally {
            cleanupAfterCompletion(status);
        }
    }

    /// Invoke {@code doRollback}, handling rollback exceptions properly.
    ///
    /// @param status object representing the transaction
    /// @param ex     the thrown application exception or error
    /// @throws TransactionException in case of rollback failure
    /// @see #doRollback
    private void doRollbackOnCommitException(DefaultTransactionStatus status, Throwable ex) throws TransactionException {
        try {
            if (status.isNewTransaction()) {
                if (status.isDebug()) {
                    logger.debug("Initiating transaction rollback after commit exception", ex);
                }
                doRollback(status);
            } else if (status.hasTransaction() && isGlobalRollbackOnParticipationFailure()) {
                if (status.isDebug()) {
                    logger.debug("Marking existing transaction as rollback-only after commit exception", ex);
                }
                doSetRollbackOnly(status);
            }
        } catch (RuntimeException | Error rbex) {
            logger.error("Commit exception overridden by rollback exception", ex);
            triggerAfterCompletion(status, TransactionSynchronization.STATUS_UNKNOWN);
            this.transactionExecutionListeners.forEach(listener -> listener.afterRollback(status, rbex));
            throw rbex;
        }
        triggerAfterCompletion(status, TransactionSynchronization.STATUS_ROLLED_BACK);
        this.transactionExecutionListeners.forEach(listener -> listener.afterRollback(status, null));
    }


    /// Trigger {@code beforeCommit} callbacks.
    ///
    /// @param status object representing the transaction
    protected final void triggerBeforeCommit(DefaultTransactionStatus status) {
        if (status.isNewSynchronization()) {
            TransactionSynchronizationUtils.triggerBeforeCommit(status.isReadOnly());
        }
    }

    /// Trigger {@code beforeCompletion} callbacks.
    ///
    /// @param status object representing the transaction
    protected final void triggerBeforeCompletion(DefaultTransactionStatus status) {
        if (status.isNewSynchronization()) {
            TransactionSynchronizationUtils.triggerBeforeCompletion();
        }
    }

    /// Trigger {@code afterCommit} callbacks.
    ///
    /// @param status object representing the transaction
    private void triggerAfterCommit(DefaultTransactionStatus status) {
        if (status.isNewSynchronization()) {
            TransactionSynchronizationUtils.triggerAfterCommit();
        }
    }

    /// Trigger {@code afterCompletion} callbacks.
    ///
    /// @param status           object representing the transaction
    /// @param completionStatus completion status according to TransactionSynchronization constants
    private void triggerAfterCompletion(DefaultTransactionStatus status, int completionStatus) {
        if (status.isNewSynchronization()) {
            List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
            TransactionSynchronizationManager.clearSynchronization();
            if (!status.hasTransaction() || status.isNewTransaction()) {
                // No transaction or new transaction for the current scope ->
                // invoke the afterCompletion callbacks immediately
                invokeAfterCompletion(synchronizations, completionStatus);
            } else if (!synchronizations.isEmpty()) {
                // Existing transaction that we participate in, controlled outside
                // the scope of this Spring transaction manager -> try to register
                // an afterCompletion callback with the existing (JTA) transaction.
                registerAfterCompletionWithExistingTransaction(status.getTransaction(), synchronizations);
            }
        }
    }

    /// Actually invoke the {@code afterCompletion} methods of the
    /// given Spring TransactionSynchronization objects.
    ///
    /// To be called by this abstract manager itself, or by special implementations
    /// of the {@code registerAfterCompletionWithExistingTransaction} callback.
    ///
    /// @param synchronizations a List of TransactionSynchronization objects
    /// @param completionStatus the completion status according to the
    /// constants in the TransactionSynchronization interface
    /// @see #registerAfterCompletionWithExistingTransaction(Object, java.util.List)
    /// @see TransactionSynchronization#STATUS_COMMITTED
    /// @see TransactionSynchronization#STATUS_ROLLED_BACK
    /// @see TransactionSynchronization#STATUS_UNKNOWN
    protected final void invokeAfterCompletion(List<TransactionSynchronization> synchronizations, int completionStatus) {
        TransactionSynchronizationUtils.invokeAfterCompletion(synchronizations, completionStatus);
    }

    /// Clean up after completion, clearing synchronization if necessary,
    /// and invoking doCleanupAfterCompletion.
    ///
    /// @param status object representing the transaction
    /// @see #doCleanupAfterCompletion
    private void cleanupAfterCompletion(DefaultTransactionStatus status) {
        status.setCompleted();
        if (status.isNewSynchronization()) {
            TransactionSynchronizationManager.clear();
        }
        try {
            if (status instanceof SupportTransactionStatus supportStatus
                    && supportStatus.supportResource != null) {
                doCleanupAfterCompletion(supportStatus.supportResource);
            }
            if (status.isNewTransaction()) {
                doCleanupAfterCompletion(status.getTransaction());
            }
        } finally {
            if (status.getSuspendedResources() != null) {
                if (status.isDebug()) {
                    logger.debug("Resuming suspended transaction after completion of inner transaction");
                }
                final Object transaction;
                if (status instanceof SupportTransactionStatus supportStatus) {
                    transaction = supportStatus.supportResource;
                } else {
                    transaction = (status.hasTransaction() ? status.getTransaction() : null);
                }
                resume(transaction, (SuspendedResourcesHolder) status.getSuspendedResources());
            }
        }
    }


    //---------------------------------------------------------------------
    // Template methods to be implemented in subclasses
    //---------------------------------------------------------------------

    /// Return a transaction object for the current transaction state.
    ///
    /// The returned object will usually be specific to the concrete transaction
    /// manager implementation, carrying corresponding transaction state in a
    /// modifiable fashion. This object will be passed into the other template
    /// methods (for example, doBegin and doCommit), either directly or as part of a
    /// DefaultTransactionStatus instance.
    ///
    /// The returned object should contain information about any existing
    /// transaction, that is, a transaction that has already started before the
    /// current {@code getTransaction} call on the transaction manager.
    /// Consequently, a {@code doGetTransaction} implementation will usually
    /// look for an existing transaction and store corresponding state in the
    /// returned transaction object.
    ///
    /// @param definition the transaction definition for the current transaction attempt
    /// @return the current transaction object
    /// @throws org.springframework.transaction.CannotCreateTransactionException if transaction support is not available
    /// @throws TransactionException                                             in case of lookup or system errors
    /// @see #doBegin
    /// @see #doCommit
    /// @see #doRollback
    /// @see DefaultTransactionStatus#getTransaction
    protected abstract Object doGetTransaction(TransactionDefinition definition) throws TransactionException;

    /// Create and bind a new session for a {@code PROPAGATION_SUPPORTS} scope.
    ///
    /// If a previous resource exists, it has already been suspended by
    /// {@code suspend(transaction)}; otherwise only transaction synchronization
    /// has been suspended by {@code suspend(null)}.
    /// Implementations must create and bind a new session, and attach it to the
    /// {@code transaction} object so that {@link #doCleanupAfterCompletion(Object)}
    /// can release it when the scope completes.
    ///
    /// If this method throws after binding the session, it must release the session itself.
    ///
    /// @param transaction the transaction object returned by
    /// {@link #doGetTransaction(TransactionDefinition)}
    /// @param definition  the transaction definition for the current transaction attempt
    /// @throws TransactionException in case of session creation or binding failure
    protected abstract void doGetSessionForPropagationSupport(Object transaction, TransactionDefinition definition)
            throws TransactionException;

    /// Check if the given transaction object indicates an existing transaction
    /// (that is, a transaction which has already started).
    ///
    /// The result will be evaluated according to the specified propagation
    /// behavior for the new transaction. An existing transaction might get
    /// suspended (in case of PROPAGATION_REQUIRES_NEW), or the new transaction
    /// might participate in the existing one (in case of PROPAGATION_REQUIRED).
    ///
    /// The default implementation returns {@code false}, assuming that
    /// participating in existing transactions is generally not supported.
    /// Subclasses are of course encouraged to provide such support.
    ///
    /// @param transaction the transaction object returned by doGetTransaction
    /// @return if there is an existing transaction
    /// @throws TransactionException in case of system errors
    /// @see #doGetTransaction(TransactionDefinition)
    protected boolean isExistingTransaction(Object transaction) throws TransactionException {
        return false;
    }

    /// Return whether the given transaction object holds a resource that must be
    /// suspended when no transaction exists.
    ///
    /// This is called only for the no-existing-transaction path. When it returns
    /// `true`, `suspend(transaction)` is called and `doSuspend` unbinds the resource.
    /// When it returns `false`, `suspend(null)` is called and only transaction
    /// synchronization is suspended.
    ///
    /// @param transaction the transaction object returned by
    /// {@link #doGetTransaction(TransactionDefinition)}
    /// @return `true` if a resource (for example, a bound read-only session) must be suspended
    /// @throws TransactionException in case of system errors
    protected abstract boolean isNeedSuspend(Object transaction) throws TransactionException;

    /// Return whether to use a savepoint for a nested transaction.
    ///
    /// Default is {@code true}, which causes delegation to DefaultTransactionStatus
    /// for creating and holding a savepoint. If the transaction object does not implement
    /// the SavepointManager interface, a NestedTransactionNotSupportedException will be
    /// thrown. Else, the SavepointManager will be asked to create a new savepoint to
    /// demarcate the start of the nested transaction.
    ///
    /// Subclasses can override this to return {@code false}, causing a further
    /// call to {@code doBegin} - within the context of an already existing transaction.
    /// The {@code doBegin} implementation needs to handle this accordingly in such
    /// a scenario. This is appropriate for JTA, for example.
    ///
    /// @see DefaultTransactionStatus#createAndHoldSavepoint
    /// @see DefaultTransactionStatus#rollbackToHeldSavepoint
    /// @see DefaultTransactionStatus#releaseHeldSavepoint
    /// @see #doBegin
    protected boolean useSavepointForNestedTransaction() {
        return true;
    }

    /// Begin a new transaction with semantics according to the given transaction
    /// definition. Does not have to care about applying the propagation behavior,
    /// as this has already been handled by this abstract manager.
    ///
    /// This method gets called when the transaction manager has decided to actually
    /// start a new transaction. Either there wasn't any transaction before, or the
    /// previous transaction has been suspended.
    ///
    /// A special scenario is a nested transaction without savepoint: If
    /// {@code useSavepointForNestedTransaction()} returns "false", this method
    /// will be called to start a nested transaction when necessary. In such a context,
    /// there will be an active transaction: The implementation of this method has
    /// to detect this and start an appropriate nested transaction.
    ///
    /// @param transaction the transaction object returned by {@code doGetTransaction}
    /// @param definition  a TransactionDefinition instance, describing propagation
    /// behavior, isolation level, read-only flag, timeout, and transaction name
    /// @throws TransactionException                                                   in case of creation or system errors
    /// @throws org.springframework.transaction.NestedTransactionNotSupportedException if the underlying transaction does not support nesting
    protected abstract void doBegin(Object transaction, TransactionDefinition definition)
            throws TransactionException;

    /// Suspend the resources of the current transaction.
    /// Transaction synchronization will already have been suspended.
    ///
    /// The default implementation throws a TransactionSuspensionNotSupportedException,
    /// assuming that transaction suspension is generally not supported.
    ///
    /// For the no-existing-transaction path, this method is called only when
    /// {@link #isNeedSuspend(Object)} returns `true`; for an existing transaction,
    /// it is called directly by the propagation handler.
    ///
    /// @param transaction the transaction object returned by {@code doGetTransaction}
    /// @return an object that holds suspended resources
    /// (will be kept unexamined for passing it into doResume)
    /// @throws org.springframework.transaction.TransactionSuspensionNotSupportedException if suspending is not supported by the transaction manager implementation
    /// @throws TransactionException                                                       in case of system errors
    /// @see #doResume
    protected Object doSuspend(Object transaction) throws TransactionException {
        final String m;
        m = String.format("Transaction manager [%s] does not support transaction suspension", getClass().getName());
        throw new TransactionSuspensionNotSupportedException(m);
    }

    /// Resume the resources of the current transaction.
    /// Transaction synchronization will be resumed afterwards.
    ///
    /// The default implementation throws a TransactionSuspensionNotSupportedException,
    /// assuming that transaction suspension is generally not supported.
    ///
    /// @param transaction        the transaction object returned by {@code doGetTransaction}
    /// @param suspendedResources the object that holds suspended resources,
    /// as returned by doSuspend
    /// @throws org.springframework.transaction.TransactionSuspensionNotSupportedException if resuming is not supported by the transaction manager implementation
    /// @throws TransactionException                                                       in case of system errors
    /// @see #doSuspend
    protected void doResume(@Nullable Object transaction, Object suspendedResources) throws TransactionException {
        final String m;
        m = String.format("Transaction manager [%s] does not support transaction suspension", getClass().getName());
        throw new TransactionSuspensionNotSupportedException(m);
    }

    /// Return whether to call {@code doCommit} on a transaction that has been
    /// marked as rollback-only in a global fashion.
    ///
    /// Does not apply if an application locally sets the transaction to rollback-only
    /// via the TransactionStatus, but only to the transaction itself being marked as
    /// rollback-only by the transaction coordinator.
    ///
    /// Default is "false": Local transaction strategies usually don't hold the rollback-only
    /// marker in the transaction itself, therefore they can't handle rollback-only transactions
    /// as part of transaction commit. Hence, AbstractPlatformTransactionManager will trigger
    /// a rollback in that case, throwing an UnexpectedRollbackException afterwards.
    ///
    /// Override this to return "true" if the concrete transaction manager expects a
    /// {@code doCommit} call even for a rollback-only transaction, allowing for
    /// special handling there. This will, for example, be the case for JTA, where
    /// {@code UserTransaction.commit} will check the read-only flag itself and
    /// throw a corresponding RollbackException, which might include the specific reason
    /// (such as a transaction timeout).
    ///
    /// If this method returns "true" but the {@code doCommit} implementation does not
    /// throw an exception, this transaction manager will throw an UnexpectedRollbackException
    /// itself. This should not be the typical case; it is mainly checked to cover misbehaving
    /// JTA providers that silently roll back even when the rollback has not been requested
    /// by the calling code.
    ///
    /// @see #doCommit
    /// @see DefaultTransactionStatus#isGlobalRollbackOnly()
    /// @see DefaultTransactionStatus#isLocalRollbackOnly()
    /// @see org.springframework.transaction.TransactionStatus#setRollbackOnly()
    /// @see org.springframework.transaction.UnexpectedRollbackException
    protected boolean shouldCommitOnGlobalRollbackOnly() {
        return false;
    }

    /// Make preparations for commit, to be performed before the
    /// {@code beforeCommit} synchronization callbacks occur.
    ///
    /// Note that exceptions will get propagated to the commit caller
    /// and cause a rollback of the transaction.
    ///
    /// @param status the status representation of the transaction
    /// @throws RuntimeException in case of errors; will be **propagated to the caller**
    /// (note: do not throw TransactionException subclasses here!)
    protected void prepareForCommit(DefaultTransactionStatus status) {
    }

    /// Perform an actual commit of the given transaction.
    ///
    /// An implementation does not need to check the "new transaction" flag
    /// or the rollback-only flag; this will already have been handled before.
    /// Usually, a straight commit will be performed on the transaction object
    /// contained in the passed-in status.
    ///
    /// @param status the status representation of the transaction
    /// @throws TransactionException in case of commit or system errors
    /// @see DefaultTransactionStatus#getTransaction
    protected abstract void doCommit(DefaultTransactionStatus status) throws TransactionException;

    /// Perform an actual rollback of the given transaction.
    ///
    /// An implementation does not need to check the "new transaction" flag;
    /// this will already have been handled before. Usually, a straight rollback
    /// will be performed on the transaction object contained in the passed-in status.
    ///
    /// @param status the status representation of the transaction
    /// @throws TransactionException in case of system errors
    /// @see DefaultTransactionStatus#getTransaction
    protected abstract void doRollback(DefaultTransactionStatus status) throws TransactionException;

    /// Set the given transaction rollback-only. Only called on rollback
    /// if the current transaction participates in an existing one.
    ///
    /// The default implementation throws an IllegalTransactionStateException,
    /// assuming that participating in existing transactions is generally not
    /// supported. Subclasses are of course encouraged to provide such support.
    ///
    /// @param status the status representation of the transaction
    /// @throws TransactionException in case of system errors
    protected void doSetRollbackOnly(DefaultTransactionStatus status) throws TransactionException {
        final String m;
        m = "Participating in existing transactions is not supported - when 'isExistingTransaction' " +
                "returns true, appropriate 'doSetRollbackOnly' behavior must be provided";
        throw new IllegalTransactionStateException(m);
    }

    /// Register the given list of transaction synchronizations with the existing transaction.
    ///
    /// Invoked when the control of the Spring transaction manager and thus all Spring
    /// transaction synchronizations end, without the transaction being completed yet. This
    /// is for example the case when participating in an existing JTA or EJB CMT transaction.
    ///
    /// The default implementation simply invokes the {@code afterCompletion} methods
    /// immediately, passing in "STATUS_UNKNOWN". This is the best we can do if there's no
    /// chance to determine the actual outcome of the outer transaction.
    ///
    /// @param transaction      the transaction object returned by {@code doGetTransaction}
    /// @param synchronizations a List of TransactionSynchronization objects
    /// @throws TransactionException in case of system errors
    /// @see #invokeAfterCompletion(java.util.List, int)
    /// @see TransactionSynchronization#afterCompletion(int)
    /// @see TransactionSynchronization#STATUS_UNKNOWN
    protected void registerAfterCompletionWithExistingTransaction(
            Object transaction, List<TransactionSynchronization> synchronizations) throws TransactionException {

        logger.debug("Cannot register Spring after-completion synchronization with existing transaction - " +
                "processing Spring after-completion callbacks immediately, with outcome status 'unknown'");
        invokeAfterCompletion(synchronizations, TransactionSynchronization.STATUS_UNKNOWN);
    }

    /// Cleanup resources after transaction completion.
    ///
    /// Called after {@code doCommit} and {@code doRollback} execution,
    /// on any outcome. The default implementation does nothing.
    ///
    /// For a regular transaction, {@code transaction} is the object returned by
    /// {@link #doGetTransaction(TransactionDefinition)}. For a {@code PROPAGATION_SUPPORTS}
    /// scope without an existing transaction, {@code transaction} is the same object,
    /// which carries the support session attached by
    /// {@link #doGetSessionForPropagationSupport(Object, TransactionDefinition)}.
    ///
    /// Should not throw any exceptions but just issue warnings on errors.
    ///
    /// @param transaction the transaction object returned by {@code doGetTransaction},
    /// carrying the support session for a {@code PROPAGATION_SUPPORTS} scope
    protected void doCleanupAfterCompletion(Object transaction) {
    }


    protected final int timeoutMillis(final int timeoutSeconds) {

        final long timeoutMillis;
        if (timeoutSeconds == TransactionDefinition.TIMEOUT_DEFAULT) {
            timeoutMillis = getDefaultTimeout() * 1000L;
        } else if (timeoutSeconds > 0) {
            timeoutMillis = timeoutSeconds * 1000L;
        } else {
            timeoutMillis = 0L;
        }

        if (timeoutMillis > Integer.MAX_VALUE) {
            throw new TransactionUsageException("timeout milliseconds greater than Integer.MAX_VALUE");
        }
        return (int) timeoutMillis;
    }


    /// @see #validateExistingTransaction(TransactionDefinition, Object)
    private static IllegalTransactionStateException transactionNotIncomplete(TransactionDefinition definition,
                                                                             boolean currentReadOnly,
                                                                             @Nullable Integer currentIsolationLevel) {

        final Isolation currentIsolation;
        if (currentIsolationLevel == null) {
            currentIsolation = null;
        } else {
            currentIsolation = SpringUtils.toSpringIsolation(currentIsolationLevel);
        }

        final String m;
        m = String.format("Participating %s which is incompatible with existing transaction[name:%s , readonly:%s, isolation:%s]",
                SpringUtils.transactionDefinitionToString(definition),
                TransactionSynchronizationManager.getCurrentTransactionName(),
                currentReadOnly,
                currentIsolation
        );
        return new IllegalTransactionStateException(m);
    }


    /// TransactionStatus variant that carries the transaction object owning a
    /// {@code PROPAGATION_SUPPORTS} session without an actual transaction.
    /// The support session is released through {@link #doCleanupAfterCompletion(Object)}
    /// when the scope completes.
    private static final class SupportTransactionStatus extends DefaultTransactionStatus {

        private final @Nullable Object supportResource;

        private SupportTransactionStatus(TransactionDefinition definition, @Nullable Object transaction,
                                         boolean newTransaction, boolean newSynchronization, boolean nested, boolean debug,
                                         @Nullable Object suspendedResources, @Nullable Object supportResource) {
            super(definition.getName(), transaction, newTransaction, newSynchronization, nested,
                    definition.isReadOnly(), debug, suspendedResources);
            this.supportResource = supportResource;
        }
    }


    //---------------------------------------------------------------------
    // Serialization support
    //---------------------------------------------------------------------

    private void readObject(ObjectInputStream ois) throws IOException, ClassNotFoundException {
        // Rely on default serialization; just initialize state after deserialization.
        ois.defaultReadObject();

        // Initialize transient fields.
        this.logger = LoggerFactory.getLogger(getClass());
    }


    /// Holder for suspended resources.
    /// Used internally by {@code suspend} and {@code resume}.
    protected static final class SuspendedResourcesHolder {

        private final @Nullable Object suspendedResources;

        private @Nullable List<TransactionSynchronization> suspendedSynchronizations;

        private @Nullable String name;

        private boolean readOnly;

        private @Nullable Integer isolationLevel;

        private boolean wasActive;

        private SuspendedResourcesHolder(Object suspendedResources) {
            this.suspendedResources = suspendedResources;
        }

        private SuspendedResourcesHolder(
                @Nullable Object suspendedResources, List<TransactionSynchronization> suspendedSynchronizations,
                @Nullable String name, boolean readOnly, @Nullable Integer isolationLevel, boolean wasActive) {

            this.suspendedResources = suspendedResources;
            this.suspendedSynchronizations = suspendedSynchronizations;
            this.name = name;
            this.readOnly = readOnly;
            this.isolationLevel = isolationLevel;
            this.wasActive = wasActive;
        }
    }

}
