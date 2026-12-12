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

package io.army.dao;

import io.army.criteria.LiteralMode;
import io.army.criteria.Select;
import io.army.criteria.Update;
import io.army.criteria.impl.SQLs;
import io.army.lang.Nullable;
import io.army.meta.*;
import io.army.modelgen._MetaBridge;
import io.army.session.SyncSession;
import io.army.session.SyncSessionContext;
import io.army.util.SQLStmts;
import io.army.util.SyncCriteria;

import java.util.List;

import static io.army.criteria.impl.SQLs.AS;
import static io.army.criteria.impl.SQLs.CONST_1;

/// This class is an abstract implementation of {@link SyncBaseDao}
///
/// @since 0.6.0
public abstract class ArmySyncBaseDao implements SyncBaseDao {

    protected final SyncSessionContext sessionContext;

    protected ArmySyncBaseDao(SyncSessionContext sessionContext) {
        this.sessionContext = sessionContext;
    }

    @Override
    public <T> void save(T domain) {
        this.sessionContext.currentSession().save(domain, saveLiteralMode());
    }

    @Override
    public <T> void batchSave(List<T> domainList) {
        if (!domainList.isEmpty()) {
            this.sessionContext.currentSession().batchSave(domainList, batchSaveLiteralMode());
        }
    }

    @Nullable
    @Override
    public <T> T get(Class<T> domainClass, Object id) {
        return findByUnique(domainClass, _MetaBridge.ID, id);
    }

    @Nullable
    @Override
    public <T> T getByUnique(Class<T> domainClass, String fieldName, Object fieldValue) {
        return findByUnique(domainClass, fieldName, fieldValue);
    }

    @Nullable
    @Override
    public <T> T findById(Class<T> domainClass, Object id) {
        return findByUnique(domainClass, _MetaBridge.ID, id);
    }

    @Nullable
    @Override
    public <T> T findByUnique(Class<T> domainClass, String fieldName, Object fieldValue) {
        final SyncSession session;
        session = this.sessionContext.currentSession();
        return findByUniqueFor(session.tableMeta(domainClass), domainClass, session, fieldName, fieldValue);
    }

    @Override
    public <T> boolean existsById(Class<T> domainClass, Object id) {
        final SyncSession session = this.sessionContext.currentSession();
        final TableMeta<T> tableMeta = session.tableMeta(domainClass);
        final PrimaryFieldMeta<T> idField = tableMeta.id();

        final Select stmt;
        stmt = SQLStmts.existsByFieldStmt(idField, id);
        return session.queryOne(stmt, idField.javaType()) != null;
    }

    @Override
    public <T> boolean existsByByField(Class<T> domainClass, String fieldName, Object fieldValue) {
        final SyncSession session = this.sessionContext.currentSession();
        final TableMeta<T> tableMeta = session.tableMeta(domainClass);
        final FieldMeta<T> field = tableMeta.field(fieldName);

        final Select stmt;
        stmt = SQLStmts.existsByFieldStmt(field, fieldValue);
        return session.queryOne(stmt, field.javaType()) != null;
    }

    @Override
    public <T> long rowCount(final Class<T> domainClass) {
        return SyncCriteria.rowCount(domainClass, this.sessionContext.currentSession());
    }


    @Override
    public <T> long updateField(Class<T> domainClass, Object id, String fieldName, Object fieldValue) {
        final SyncSession session = this.sessionContext.currentSession();
        final Update stmt;
        stmt = SQLStmts.updateFieldStmt(session.tableMeta(domainClass), id, fieldName, fieldValue);
        return session.update(stmt);
    }

    @Override
    public <T, F> long updateFieldWhenMatch(Class<T> domainClass, Object id, String fieldName, F fieldValue, @Nullable F defaultValue) {
        final SyncSession session = this.sessionContext.currentSession();
        final Update stmt;
        stmt = SQLStmts.updateFieldWhenMatchStmt(session.tableMeta(domainClass), id, fieldName, fieldValue, defaultValue);
        return session.update(stmt);
    }

    @Override
    public <T> List<T> findAll(Class<T> domainClass) {
        return findAllWithFieldSort(domainClass, TableMeta.ID, null);
    }

    @Override
    public <T> List<T> findAllWithIdSort(Class<T> domainClass, @Nullable Boolean asc) {
        return findAllWithFieldSort(domainClass, TableMeta.ID, asc);
    }

    @Override
    public <T> List<T> findAllWithFieldSort(Class<T> domainClass, String fieldName, @Nullable Boolean asc) {
        final SyncSession session = this.sessionContext.currentSession();
        final Select stmt;
        stmt = SQLStmts.findAllStmt(session, domainClass, fieldName, asc);
        return session.queryList(stmt, domainClass);
    }

    @Nullable
    @Override
    public <T, F> F findExtremumId(Class<T> domainClass, Class<F> idClass, boolean max) {
        return findExtremumField(domainClass, idClass, TableMeta.ID, max);
    }

    @Nullable
    @Override
    public <T, F> F findExtremumField(Class<T> domainClass, Class<F> fieldClass, String fieldName, boolean max) {
        final SyncSession session = this.sessionContext.currentSession();
        final TableMeta<T> tableMeta = session.tableMeta(domainClass);
        final FieldMeta<T> field = tableMeta.field(fieldName);

        final Select stmt;
        stmt = SQLs.query()
                .select(tableMeta.field(fieldName))
                .from(tableMeta, AS, "t")
                .orderBy(oc -> {
                    if (max) {
                        oc.accept(field.desc());
                    } else {
                        oc.accept(field.asc());
                    }
                })
                .asQuery();

        return session.queryOne(stmt, fieldClass);
    }

    @Override
    public <T> boolean existsAnyRow(Class<T> domainClass) {
        final SyncSession session = this.sessionContext.currentSession();
        final TableMeta<T> tableMeta = session.tableMeta(domainClass);

        final Select stmt;
        stmt = SQLs.query()
                .select(tableMeta.id())
                .from(tableMeta, AS, "t")
                .limit(CONST_1)
                .asQuery();
        return session.queryOne(stmt, Object.class) != null;
    }

    @Nullable
    protected static <T, R> R findByUniqueFor(final TableMeta<T> domainTable, final Class<R> returnClass,
                                              final SyncSession session, final String fieldName,
                                              final Object fieldValue) {
        final Select stmt;
        stmt = SQLStmts.queryDomainByUniqueStmtFor(domainTable, fieldName, fieldValue);
        return session.queryOne(stmt, returnClass);
    }

    protected LiteralMode saveLiteralMode() {
        return LiteralMode.DEFAULT;
    }

    protected LiteralMode batchSaveLiteralMode() {
        return LiteralMode.DEFAULT;
    }


    protected final SyncSession session() {
        return this.sessionContext.currentSession();
    }


    protected final <T> TableMeta<T> tableMetaOf(T domain) {
        return tableMetaOf(this.sessionContext.currentSession(), domain);
    }

    @SuppressWarnings("unchecked")
    protected final <T> TableMeta<T> tableMetaOf(SyncSession session, T domain) {
        final Class<T> domainClass = (Class<T>) domain.getClass();
        return session.tableMeta(domainClass);
    }

    protected final <T> SimpleTableMeta<T> simpleTableMeta(T domain) {
        return (SimpleTableMeta<T>) tableMetaOf(this.sessionContext.currentSession(), domain);
    }


    protected final <T> SimpleTableMeta<T> simpleTableMeta(SyncSession session, T domain) {
        return (SimpleTableMeta<T>) tableMetaOf(session, domain);
    }

    protected final <T> ChildTableMeta<T> childTableMeta(T domain) {
        return (ChildTableMeta<T>) tableMetaOf(this.sessionContext.currentSession(), domain);
    }


    protected final <T> ChildTableMeta<T> childTableMeta(SyncSession session, T domain) {
        return (ChildTableMeta<T>) tableMetaOf(session, domain);
    }

    protected final <P, T> ComplexTableMeta<P, T> complexTableMeta(T domain) {
        return (ComplexTableMeta<P, T>) tableMetaOf(this.sessionContext.currentSession(), domain);
    }


    protected final <P, T> ComplexTableMeta<P, T> complexTableMeta(SyncSession session, T domain) {
        return (ComplexTableMeta<P, T>) tableMetaOf(session, domain);
    }


}
