## army-spring

This module provides Spring Framework integration for the Army database access framework.

### Main Packages

#### io.army.spring.sync

Spring integration for blocking (synchronous) sessions.

- **`ArmySyncSessionFactoryBean`**: Spring FactoryBean for creating `SyncSessionFactory`.
- **`AbstractArmySyncTransactionManager`**: Abstract base with support-session handling for `PROPAGATION_SUPPORTS`.
- **`ArmySyncLocalSessionTransactionManager`**: Session-oriented local transaction manager for single-statement reads.
- **`ArmySyncLocalTransactionManager`**: Existing Spring PlatformTransactionManager; no support session for `SUPPORTS` without a transaction.
- **`SyncBaseService`**: Base service interface with common CRUD operations.
- **`ArmySyncBaseService<D>`**: Abstract base service class with transaction support.
- **`SpringSyncSessionContext`**: Session context that integrates with Spring's ThreadLocal.

#### io.army.spring

Shared Spring integration utilities.

- **`ArmySessionFactoryBeanSupport`**: Base class for Army session factory beans.
- **`SpringArmyEnvironment`**: Army environment that reads from Spring's environment.
- **`TransactionTemplate`**: Template interface for programmatic transaction management.

### Key Features

1. **Spring Transaction Integration**: Integrates with Spring's transaction management.
2. **Session Factory Beans**: Easy configuration of Army session factories as Spring beans.
3. **DataSource Integration**: Works with Spring-managed DataSources (HikariCP, Druid).
4. **Programmatic Transactions**: Use `TransactionTemplate` for explicit transaction control.
5. **Session-only SUPPORTS**: single-statement reads can bind a session without opening a database transaction.

### Transaction Managers

Army provides two Spring transaction manager implementations:

| Manager | Behavior | Best for |
| --- | --- | --- |
| `ArmySyncLocalTransactionManager` | `SUPPORTS` without a transaction runs with an empty status; no session is bound | Existing behavior; no session-only read path |
| `ArmySyncLocalSessionTransactionManager` | `SUPPORTS` without a transaction binds a session without opening a database transaction | Services with many single-statement reads |

#### Why a session-oriented manager?

Many data access operations are **single-statement** operations: a lookup by primary key, an `exists` check, a `count`.
They do not need `BEGIN/COMMIT`, and they do not need a transaction-level snapshot. Opening a real transaction for them
only adds a database round trip and holds a connection longer.

A service is **read-heavy** when most of its data access calls are reads (`SELECT`) rather than writes
(`INSERT` / `UPDATE` / `DELETE`). The benefit of this manager is proportional to the number of single-statement reads:
each one avoids a `BEGIN/COMMIT` round trip. The precise condition is not "the service is read-heavy", but:

> many reads are single-statement and do not need a transaction-level snapshot.

A read-heavy service whose reads span multiple statements and need a consistent snapshot still uses a real read-only
transaction.

The previous model also bound a session without starting a database transaction, but represented "no transaction"
with a separate flag. The new design uses standard Spring `PROPAGATION_SUPPORTS` semantics:

- no outer transaction: create and bind a session, but do not start a database transaction;
- outer transaction: join it as usual;
- scope completion: unbind and close the session.

#### `AbstractArmySyncTransactionManager` vs `AbstractPlatformTransactionManager`

| Dimension | Spring base | This class |
| --- | --- | --- |
| `PROPAGATION_SUPPORTS` without transaction | empty status, no session | binds a support session without starting a database transaction |
| Nested scopes | the bound session is not suspended before a new scope | the bound session is suspended and restored around the new scope |
| Isolation validation | equality | compatibility (existing level must be at least as strong as requested) |
| SUPPORTS participation validation | follows `validateExistingTransaction` | independent `validateExistingTransactionForSupports`, default `false` |
| Support session release | not applicable | released when the scope completes |

#### `ArmySyncLocalSessionTransactionManager` vs `ArmySyncLocalTransactionManager`

| Dimension | `ArmySyncLocalTransactionManager` | `ArmySyncLocalSessionTransactionManager` |
| --- | --- | --- |
| `SUPPORTS` without transaction | no session; empty status | binds a support session without starting a database transaction |
| Nested scopes | the bound session is not suspended before a new scope | the bound session is suspended and restored around the new scope |
| Isolation validation | equality | compatibility (existing level must be at least as strong as requested) |
| `PROPAGATION_NOT_SUPPORTED` | the suspended session cannot be restored | the suspended session is restored |
| Support session release | not applicable | released when the scope completes |

#### Isolation and read-only validation

When a definition joins an existing transaction, the existing transaction's isolation level and read-only flag
apply to the inner scope. Validation is opt-in:

| Flag | Applies to | Default | Recommended |
| --- | --- | --- | --- |
| `validateExistingTransaction` | `REQUIRED` / `MANDATORY` joining an existing transaction | `false` | `true` |
| `validateExistingTransactionForSupports` | `SUPPORTS` joining an existing transaction | `false` | `true` |

When enabled, a join is rejected if:

- the existing isolation level is weaker than the requested one
  (`READ_UNCOMMITTED < READ_COMMITTED < REPEATABLE_READ < SERIALIZABLE`);
- the existing transaction does not declare an isolation level;
- the inner definition is read-write and the existing transaction is read-only.

Both flags default to `false`. Setting both to `true` in production is recommended: an incompatible inner
definition then fails fast instead of silently inheriting the outer transaction's isolation.

`executeSingle` uses `Isolation.DEFAULT`, so it does not request a specific isolation level; it joins the outer
transaction's isolation. If `validateExistingTransactionForSupports` is enabled, a read-write `executeSingle`
cannot join a read-only outer transaction.

#### Choosing a propagation

```java
// Single-statement read: no database transaction
@Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
public User findUser(long userId) {
    return this.userDao.findById(userId);
}

// Multi-statement read that needs a consistent snapshot: real read-only transaction
@Transactional(readOnly = true)
public List<Order> queryOrders(long userId) {
    List<Order> orders = this.orderDao.findByUser(userId);
    orders.forEach(order -> order.items = this.itemDao.findByOrder(order.id));
    return orders;
}

// Write: real transaction
@Transactional
public void renameConversation(long id, String name) {
    this.conversationDao.rename(id, name);
}
```

Programmatic form, using `TransactionTemplate#executeSingle` and `#executeSingleNoNull`:

```java
// Single-statement read, result may be null
final User user;
user = this.transactionTemplate.executeSingle(true,
        _ -> this.userDao.findById(userId));

// Single-statement read, result must be non-null
final User requiredUser;
requiredUser = this.transactionTemplate.executeSingleNoNull(true,
        _ -> this.userDao.getById(userId));
```

Notes:

- With `SUPPORTS` and no outer transaction, writes would run in autocommit. Use `SUPPORTS` for reads; use `REQUIRED` for writes.
- The support session is bound to the thread, so `SyncSessionContext.currentSession()` works inside the method.
- The support session is closed on commit, rollback, or exception.
- For nested scopes, the outer session is suspended before a new scope and restored afterwards.

---

## Service Layer

The service layer provides transactional data access through `TransactionTemplate`.

### Base Service Interface

```java
public interface SyncBaseService {
    <T> void save(T domain);

    <T> void batchSave(List<T> domainList);

    <T> T get(Class<T> domainClass, Object id);

    <T> T getByUnique(Class<T> domainClass, String fieldName, Object fieldValue);

    <T> boolean existsById(Class<T> domainClass, Object id);

    <T> long rowCount(Class<T> domainClass);

    <T> long updateField(Class<T> domainClass, Object id, String fieldName, Object fieldValue);
}
```

### Abstract Base Service Implementation

`ArmySyncBaseService<D>` implements `SyncBaseService` and provides transactional wrappers:

```java
public abstract class ArmySyncBaseService<D extends SyncBaseDao> implements SyncBaseService {

    protected final TransactionTemplate transactionTemplate;

    public ArmySyncBaseService(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public <T> void save(T domain) {
        this.transactionTemplate.executeWithoutResult(Isolation.READ_COMMITTED, false,
                _ -> getDao().save(domain)
        );
    }

    @Override
    public <T> T get(Class<T> domainClass, Object id) {
        return this.transactionTemplate.execute(Isolation.READ_COMMITTED, true,
                _ -> getDao().get(domainClass, id)
        );
    }

    protected abstract D getDao();
}
```

### Domain-Specific Service

Extend `ArmySyncBaseService` to implement domain-specific operations:

```java

@Service("stockChatConversationService")
public class StockChatConversationServiceImpl extends AbstractStockBaseService
        implements StockChatConversationService {

    private final StockChatConversationDao stockChatConversationDao;

    public StockChatConversationServiceImpl(TransactionTemplate transactionTemplate,
                                            StockChatConversationDao stockChatConversationDao) {
        super(transactionTemplate);
        this.stockChatConversationDao = stockChatConversationDao;
    }

    @Override
    public List<StockChatConversation> queryUserConversation(long userId) {
        return this.transactionTemplate.executeNoNull(true,
                _ -> this.stockChatConversationDao.queryUserConversation(userId)
        );
    }

    @Override
    public long deleteConversation(long userId, long conversationId) {
        return this.transactionTemplate.executeNoNull(Isolation.READ_COMMITTED, false,
                _ -> this.stockChatConversationDao.deleteConversation(userId, conversationId)
        );
    }

    @Override
    protected StockBaseDao getDao() {
        return this.stockChatConversationDao;
    }
}
```

**Key Points**:

- Read operations use `readOnly=true`
- Write operations use `Isolation.READ_COMMITTED, readOnly=false`
- `executeNoNull()` for methods that should never return null
- `execute()` for methods that may return null
- `executeWithoutResult()` for void methods

---

## DAO Layer

The DAO layer provides session-based data access.

### Base DAO Interface

```java
public interface SyncBaseDao {
    <T> void save(T domain);

    <T> void batchSave(List<T> domainList);

    <T> T get(Class<T> domainClass, Object id);
    // ... other CRUD methods
}
```

### Base DAO Implementation

```java

@Repository("armyStockBaseDao")
public class ArmyStockBaseDao extends ArmySyncBaseDao implements StockBaseDao {

    public ArmyStockBaseDao(SyncSessionContext sessionContext) {
        super(sessionContext);
    }
}
```

### Domain-Specific DAO

Extend the base DAO to implement domain-specific queries using Army's Criteria API:

```java

@Repository("stockChatConversationDao")
public class StockChatConversationDaoImpl extends ArmyStockBaseDao
        implements StockChatConversationDao {

    public StockChatConversationDaoImpl(SyncSessionContext sessionContext) {
        super(sessionContext);
    }

    @Override
    public List<StockChatConversation> queryUserConversation(long userId) {
        final Select stmt = SQLs.query()
                .select("t", PERIOD, StockChatConversation_.T)
                .from(StockChatConversation_.T, AS, "t")
                .where(StockChatConversation_.userId.equal(userId))
                .orderBy(StockChatConversation_.id.desc())
                .asQuery();
        return this.sessionContext.currentSession()
                .queryObjectList(stmt, StockChatConversation::new);
    }

    @Override
    public long deleteConversation(long userId, long conversationId) {
        final String w1 = "w1";
        final Delete stmt = Postgres.singleDelete()
                .with(w1).as(ws -> ws.deleteFrom(StockChatConversation_.T, AS, "t")
                        .where(StockChatConversation_.userId.equal(userId))
                        .and(StockChatConversation_.id.equal(conversationId))
                        .returning(StockChatConversation_.id)
                        .asReturningDelete()
                ).space()
                .deleteFrom(StockChatMemory_.T, AS, "t")
                .using(w1)
                .where(StockChatMemory_.conversationId.equal(refField(w1, StockChatConversation_.ID)))
                .asDelete();
        return this.sessionContext.currentSession().update(stmt);
    }
}
```

**Key Points**:

- Use `this.sessionContext.currentSession()` to get the current session
- Build queries using Army's Criteria API (`SQLs.query()`, `Postgres.singleDelete()`, etc.)
- Use generated metamodel classes (`StockChatConversation_`, `StockChatMemory_`) for type-safe field references
- Use `queryObjectList()` for list queries, `queryOne()` for single results, `update()` for write operations

---

## TransactionTemplate

The `TransactionTemplate` interface provides programmatic transaction management.

### Interface Methods

| Method                                                                           | Description                               |
|----------------------------------------------------------------------------------|-------------------------------------------|
| `execute(boolean readOnly, TransactionCallback<T>)`                              | Execute with read-only flag               |
| `execute(Isolation, boolean readOnly, TransactionCallback<T>)`                   | Execute with isolation level              |
| `execute(TransactionDefinition, TransactionCallback<T>)`                         | Execute with full definition              |
| `executeNoNull(boolean readOnly, TransactionCallback<T>)`                        | Execute, never return null                |
| `executeNoNull(Isolation, boolean readOnly, TransactionCallback<T>)`             | Execute with isolation, never return null |
| `executeWithoutResult(boolean readOnly, Consumer<TransactionStatus>)`            | Execute void operation                    |
| `executeWithoutResult(Isolation, boolean readOnly, Consumer<TransactionStatus>)` | Execute void with isolation               |

### Static Factory Methods

Create `TransactionDefinition` instances:

```java
TransactionDefinition def = TransactionTemplate.of(Isolation.READ_COMMITTED, false);
TransactionDefinition def = TransactionTemplate.of(Propagation.REQUIRED, Isolation.READ_COMMITTED, false);
TransactionDefinition def = TransactionTemplate.of(Propagation.REQUIRED, Isolation.READ_COMMITTED, false, 30);
```

### Usage Patterns

**Read Operation** (returns nullable):

```java
return this.transactionTemplate.execute(true,_ ->this.dao.

someQuery(param));
```

**Read Operation** (never null):

```java
return this.transactionTemplate.executeNoNull(true,_ ->this.dao.

someQuery(param));
```

**Write Operation**:

```java
return this.transactionTemplate.executeNoNull(Isolation.READ_COMMITTED, false,_ ->this.dao.

someUpdate(param));
```

**Void Operation**:

```java
this.transactionTemplate.executeWithoutResult(Isolation.READ_COMMITTED, false,_ ->this.dao.

someSave(entity));
```

---

## Spring Boot Configuration

```java

@Configuration
public class ArmyConfig {

    @Bean
    public SyncSessionFactory sessionFactory(DataSource dataSource) {
        return new ArmySyncSessionFactoryBean()
                .setDataSource(dataSource)
                .setDatabase(Database.POSTGRESQL)
                .afterPropertiesSet();
    }

    @Bean
    public PlatformTransactionManager transactionManager(SyncSessionFactory factory) {
        // Single-statement reads: no database transaction when SUPPORTS is used
        final ArmySyncLocalSessionTransactionManager manager;
        manager = ArmySyncLocalSessionTransactionManager.create(factory);
        manager.setValidateExistingTransaction(true);
        manager.setValidateExistingTransactionForSupports(true);
        return manager;
    }
}
```

### Dependencies

- **`army-core`**: Core Army types and criteria API.
- **`army-sync`**: Synchronous session API.
- **Spring Framework**: Spring Core, Spring Context, Spring Transaction.
