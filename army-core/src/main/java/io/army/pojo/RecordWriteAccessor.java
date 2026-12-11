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

package io.army.pojo;

import io.army.lang.Nullable;
import io.army.util.ClassUtils;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;

final class RecordWriteAccessor implements RecordAccessor {

    static RecordWriteAccessor createRecordAccessor(Class<?> recordClass, Map<String, Class<?>> fieldTypeMap,
                                                    Map<String, ValueReader> readerMap) {

        final RecordComponent[] fieldMeta = recordClass.getRecordComponents();
        final Class<?>[] paramClassArray = new Class<?>[fieldMeta.length];
        for (int i = 0; i < fieldMeta.length; i++) {
            paramClassArray[i] = fieldMeta[i].getType();
        }

        try {
            final Constructor<?> constructor;
            constructor = recordClass.getConstructor(paramClassArray);

            return new RecordWriteAccessor(recordClass, fieldTypeMap, readerMap, fieldMeta, constructor);
        } catch (NoSuchMethodException e) {
            String m = String.format("recordClass[%s] not found constructor", ClassUtils.safeClassName(recordClass));
            throw new RuntimeException(m, e);
        }

    }

    private final Class<?> recordClass;

    private final Map<String, Class<?>> fieldTypeMap;

    private final Map<String, ValueReader> readerMap;

    private final RecordComponent[] fieldMeta;

    private final Constructor<?> constructor;

    private RecordWriteAccessor(Class<?> recordClass, Map<String, Class<?>> fieldTypeMap,
                                Map<String, ValueReader> readerMap,
                                RecordComponent[] fieldMeta,
                                Constructor<?> constructor) {
        this.recordClass = recordClass;
        this.fieldTypeMap = Map.copyOf(fieldTypeMap);
        this.readerMap = Map.copyOf(readerMap);
        this.fieldMeta = fieldMeta;
        this.constructor = constructor;
    }

    @Override
    public int getIndex(String propertyName) {
        throw dontSupportIndex();
    }

    @Override
    public boolean isReadable(int index) {
        throw dontSupportIndex();
    }

    @Override
    public boolean isReadable(String propertyName) {
        return this.readerMap.get(propertyName) != null;
    }

    @Nullable
    @Override
    public Object get(Object target, final int index) throws ObjectAccessException {
        throw dontSupportIndex();
    }

    @Nullable
    @Override
    public Object get(final Object target, final String propertyName) throws ObjectAccessException {

        final ValueReader reader = this.readerMap.get(propertyName);

        if (reader == null) {
            throw ObjectAccessorFactory.invalidProperty(this.recordClass, propertyName);
        }

        final Object value;
        if (target instanceof Map) {
            value = ((Map<?, ?>) target).get(propertyName);
        } else if (this.recordClass.isInstance(target)) {
            try {
                value = reader.get(target);
            } catch (Exception e) {
                throw ObjectAccessorFactory.accessError(this.recordClass, propertyName, e);
            }
        } else {
            throw ObjectAccessorFactory.invalidProperty(this.recordClass, propertyName);
        }
        return value;
    }

    @Override
    public Set<String> readablePropertySet() {
        return this.readerMap.keySet();
    }

    @Override
    public Class<?> getJavaType(String propertyName) {
        final Class<?> javaType = this.fieldTypeMap.get(propertyName);
        if (javaType == null) {
            throw ObjectAccessorFactory.invalidProperty(this.recordClass, propertyName);
        }
        return javaType;
    }

    @Override
    public Class<?> getJavaType(int index) {
        throw dontSupportIndex();
    }

    @Override
    public Class<?> getAccessedType() {
        return this.recordClass;
    }

    @Override
    public boolean isWritable(int index) {
        throw dontSupportIndex();
    }

    @Override
    public boolean isWritable(String propertyName) {
        return this.readerMap.get(propertyName) != null;
    }

    @Override
    public boolean isWritable(int index, Class<?> valueType) {
        throw dontSupportIndex();
    }

    @Override
    public boolean isWritable(String propertyName, Class<?> valueType) {
        final Class<?> fieldType = this.fieldTypeMap.get(propertyName);
        return fieldType != null && fieldType.isAssignableFrom(valueType);
    }


    @Override
    public void set(final Object target, final int index, @Nullable Object value) throws ObjectAccessException {
        throw dontSupportIndex();
    }

    @SuppressWarnings("unchecked")
    @Override
    public void set(Object target, String propertyName, @Nullable Object value) throws ObjectAccessException {
        if (!(target instanceof Map<?, ?>)) {
            throw notMapError(target);
        }

        if (value != null && !isWritable(propertyName, value.getClass())) {
            throw notWritable(propertyName, value.getClass());
        }

        if (value == null && target instanceof ConcurrentMap) {
            ((Map<String, Object>) target).remove(propertyName);
        } else {
            ((Map<String, Object>) target).put(propertyName, value);
        }
    }

    @Override
    public Set<String> writablePropertySet() {
        return this.readerMap.keySet();
    }


    @Override
    public Record createRecord(Map<String, ?> fieldToMap) {
        final RecordComponent[] fieldMeta = this.fieldMeta;
        final Object[] paramArray = new Object[fieldMeta.length];

        for (int i = 0; i < fieldMeta.length; i++) {
            paramArray[i] = fieldToMap.get(fieldMeta[i].getName());
        } // loop

        try {
            return (Record) this.constructor.newInstance(paramArray);
        } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
            String m = String.format("create record failed, %s", e.getMessage());
            throw new RuntimeException(m, e);
        }
    }


    private ObjectAccessException notWritable(String fieldName, Class<?> valueType) {
        String m = String.format("%s.field[fieldName:%s] is not writable with value[type:%s]",
                ClassUtils.safeClassName(this.recordClass.getName()),
                fieldName,
                valueType.getName()
        );
        return new ObjectAccessException(m);
    }

    private static ObjectAccessException notMapError(Object target) {
        String m = String.format("target[%s] is not map", ClassUtils.safeClassName(target));
        return new ObjectAccessException(m);
    }

    private static ObjectAccessException dontSupportIndex() {
        String m = String.format("index is not supported by %s", RecordAccessor.class.getName());
        return new ObjectAccessException(m);
    }



}
