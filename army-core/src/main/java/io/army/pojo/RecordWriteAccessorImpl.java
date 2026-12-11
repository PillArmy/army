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
import io.army.util.FuncClassValue;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;

final class RecordWriteAccessorImpl implements RecordWriteAccessor {

    static RecordWriteAccessorImpl createRecordWriteAccessor(Class<?> recordClass) {
        if (!recordClass.isRecord()) {
            throw new IllegalArgumentException("recordClass is not record");
        }
        return new RecordWriteAccessorImpl(PAIR_CLASS_VALUE.get(recordClass));
    }

    private static final ClassValue<RecordMeta> PAIR_CLASS_VALUE = FuncClassValue.create(RecordWriteAccessorImpl::creatPair);


    private final RecordMeta meta;

    private RecordWriteAccessorImpl(RecordMeta meta) {
        this.meta = meta;
    }


    @Override
    public int getIndex(String propertyName) {
        return this.meta.accessor.getIndex(propertyName);
    }

    @Override
    public boolean isReadable(int index) {
        throw dontSupportIndex();
    }

    @Override
    public boolean isReadable(String propertyName) {
        return this.meta.accessor.isReadable(propertyName);
    }

    @Nullable
    @Override
    public Object get(Object target, final int index) throws ObjectAccessException {
        throw dontSupportIndex();
    }

    @Nullable
    @Override
    public Object get(Object target, String propertyName) throws ObjectAccessException {
        if (!(target instanceof Map<?, ?>)) {
            throw notMapError(target);
        } else if (!this.meta.accessor.isReadable(propertyName)) {
            throw new ObjectAccessException(String.format("property %s is not readable", propertyName));
        }
        return ((Map<?, ?>) target).get(propertyName);
    }

    @Override
    public Set<String> readablePropertySet() {
        return this.meta.accessor.readablePropertySet();
    }

    @Override
    public Class<?> getJavaType(String propertyName) {
        return this.meta.accessor.getJavaType(propertyName);
    }

    @Override
    public Class<?> getJavaType(int index) {
        throw dontSupportIndex();
    }

    @Override
    public Class<?> getAccessedType() {
        return this.meta.accessor.getAccessedType();
    }

    @Override
    public boolean isWritable(int index) {
        throw dontSupportIndex();
    }

    @Override
    public boolean isWritable(String propertyName) {
        return this.meta.accessor.isReadable(propertyName);
    }

    @Override
    public boolean isWritable(int index, Class<?> valueType) {
        throw dontSupportIndex();
    }

    @Override
    public boolean isWritable(String propertyName, Class<?> valueType) {
        return this.meta.accessor.getJavaType(propertyName)
                .isAssignableFrom(valueType);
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
        return this.meta.accessor.readablePropertySet();
    }


    @Override
    public Record createRecord(Map<String, ?> fieldToMap) {
        final RecordComponent[] fieldMeta = this.meta.fieldMeta;
        final Object[] paramArray = new Object[fieldMeta.length];

        for (int i = 0; i < fieldMeta.length; i++) {
            paramArray[i] = fieldToMap.get(fieldMeta[i].getName());
        } // loop

        try {
            return (Record) this.meta.constructor.newInstance(paramArray);
        } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
            String m = String.format("create record failed, %s", e.getMessage());
            throw new RuntimeException(m);
        }
    }


    private ObjectAccessException notWritable(String fieldName, Class<?> valueType) {
        String m = String.format("%s.field[fieldName:%s] is not writable with value[type:%s]",
                ClassUtils.safeClassName(this.meta.accessor.getAccessedType().getName()),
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
        String m = String.format("index is not supported by %s", RecordWriteAccessor.class.getName());
        return new ObjectAccessException(m);
    }


    private static RecordMeta creatPair(Class<?> recordClass) {

        final RecordComponent[] fieldMeta = recordClass.getRecordComponents();
        final Class<?>[] paramClassArray = new Class<?>[fieldMeta.length];
        for (int i = 0; i < fieldMeta.length; i++) {
            paramClassArray[i] = fieldMeta[i].getType();
        }

        final ObjectAccessor accessor = ObjectAccessorFactory.forPojo(recordClass);

        try {
            final Constructor<?> constructor;
            constructor = recordClass.getConstructor(paramClassArray);

            return new RecordMeta(accessor, fieldMeta, constructor);
        } catch (NoSuchMethodException e) {
            String m = String.format("recordClass[%s] not found constructor", ClassUtils.safeClassName(recordClass));
            throw new RuntimeException(m, e);
        }
    }


    private static final class RecordMeta {

        private final ObjectAccessor accessor;

        private final RecordComponent[] fieldMeta;

        private final Constructor<?> constructor;

        private RecordMeta(ObjectAccessor accessor, RecordComponent[] fieldMeta, Constructor<?> constructor) {
            this.accessor = accessor;
            this.fieldMeta = fieldMeta;
            this.constructor = constructor;
        }

    } // Pair


}
