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

import io.army.dao.SyncBaseDao;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionCallback;

import java.util.List;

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
    public <T> void batchSave(List<T> domainList) {
        this.transactionTemplate.executeWithoutResult(Isolation.READ_COMMITTED, false,
                _ -> getDao().batchSave(domainList)
        );
    }

    @Nullable
    @Override
    public <T> T get(Class<T> domainClass, Object id) {
        final TransactionCallback<T> action;
        action = _ -> getDao().get(domainClass, id);

        final T t;
        if (isUseExecuteSingle()) {
            t = this.transactionTemplate.executeSingle(true, action);
        } else {
            t = this.transactionTemplate.execute(Isolation.READ_COMMITTED, true, action);
        }

        return t;
    }

    @Nullable
    @Override
    public <T> T getByUnique(Class<T> domainClass, String fieldName, Object fieldValue) {
        final TransactionCallback<T> action;
        action = _ -> getDao().getByUnique(domainClass, fieldName, fieldValue);

        final T t;
        if (isUseExecuteSingle()) {
            t = this.transactionTemplate.executeSingle(true, action);
        } else {
            t = this.transactionTemplate.execute(Isolation.READ_COMMITTED, true, action);
        }

        return t;
    }

    @Nullable
    @Override
    public <T> T findById(Class<T> domainClass, Object id) {
        final TransactionCallback<T> action;
        action = _ -> getDao().findById(domainClass, id);

        final T t;
        if (isUseExecuteSingle()) {
            t = this.transactionTemplate.executeSingle(true, action);
        } else {
            t = this.transactionTemplate.execute(Isolation.READ_COMMITTED, true, action);
        }

        return t;
    }

    @Nullable
    @Override
    public <T> T findByUnique(Class<T> domainClass, String fieldName, Object fieldValue) {
        final TransactionCallback<T> action;
        action = _ -> getDao().findByUnique(domainClass, fieldName, fieldValue);

        final T t;
        if (isUseExecuteSingle()) {
            t = this.transactionTemplate.executeSingle(true, action);
        } else {
            t = this.transactionTemplate.execute(Isolation.READ_COMMITTED, true, action);
        }

        return t;
    }

    @Override
    public <T> boolean existsById(Class<T> domainClass, Object id) {
        final TransactionCallback<Boolean> action;
        action = _ -> getDao().existsById(domainClass, id);

        final boolean result;
        if (isUseExecuteSingle()) {
            result = this.transactionTemplate.executeSingleNonNull(true, action);
        } else {
            result = this.transactionTemplate.executeNonNull(Isolation.READ_COMMITTED, true, action);
        }

        return result;
    }

    @Override
    public <T> boolean existsByByField(Class<T> domainClass, String fieldName, Object fieldValue) {
        final TransactionCallback<Boolean> action;
        action = _ -> getDao().existsByByField(domainClass, fieldName, fieldValue);

        final boolean result;
        if (isUseExecuteSingle()) {
            result = this.transactionTemplate.executeSingleNonNull(true, action);
        } else {
            result = this.transactionTemplate.executeNonNull(Isolation.READ_COMMITTED, true, action);
        }

        return result;
    }

    @Override
    public <T> long rowCount(Class<T> domainClass) {
        final TransactionCallback<Long> action;
        action = _ -> getDao().rowCount(domainClass);

        final long count;
        if (isUseExecuteSingle()) {
            count = this.transactionTemplate.executeSingleNonNull(true, action);
        } else {
            count = this.transactionTemplate.executeNonNull(Isolation.READ_COMMITTED, true, action);
        }

        return count;
    }

    @Override
    public <T> long updateField(Class<T> domainClass, Object id, String fieldName, Object fieldValue) {
        return this.transactionTemplate.executeNonNull(Isolation.READ_COMMITTED, false,
                _ -> getDao().updateField(domainClass, id, fieldName, fieldValue)
        );
    }

    @Override
    public <T, F> long updateFieldWhenMatch(Class<T> domainClass, Object id, String fieldName, F fieldValue, @Nullable F defaultValue) {
        return this.transactionTemplate.executeNonNull(Isolation.READ_COMMITTED, false,
                _ -> getDao().updateFieldWhenMatch(domainClass, id, fieldName, fieldValue, defaultValue)
        );
    }

    @Override
    public <T> List<T> findAll(Class<T> domainClass) {
        final TransactionCallback<List<T>> action;
        action = _ -> getDao().findAll(domainClass);

        final List<T> list;
        if (isUseExecuteSingle()) {
            list = this.transactionTemplate.executeSingleNonNull(true, action);
        } else {
            list = this.transactionTemplate.executeNonNull(Isolation.READ_COMMITTED, true, action);
        }

        return list;
    }

    @Override
    public <T> List<T> findAllWithIdSort(Class<T> domainClass, @Nullable Boolean asc) {
        final TransactionCallback<List<T>> action;
        action = _ -> getDao().findAllWithIdSort(domainClass, asc);

        final List<T> list;
        if (isUseExecuteSingle()) {
            list = this.transactionTemplate.executeSingleNonNull(true, action);
        } else {
            list = this.transactionTemplate.executeNonNull(Isolation.READ_COMMITTED, true, action);
        }

        return list;
    }

    @Override
    public <T> List<T> findAllWithFieldSort(Class<T> domainClass, String fieldName, @Nullable Boolean asc) {
        final TransactionCallback<List<T>> action;
        action = _ -> getDao().findAllWithFieldSort(domainClass, fieldName, asc);

        final List<T> list;
        if (isUseExecuteSingle()) {
            list = this.transactionTemplate.executeSingleNonNull(true, action);
        } else {
            list = this.transactionTemplate.executeNonNull(Isolation.READ_COMMITTED, true, action);
        }

        return list;
    }

    protected abstract D getDao();


    protected boolean isUseExecuteSingle() {
        return this.transactionTemplate.isSupportsExecuteSingle();
    }


}
