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
import java.util.HashMap;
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
        return this.meta.accessor.isReadable(index);
    }

    @Override
    public boolean isReadable(String propertyName) {
        return this.meta.accessor.isReadable(propertyName);
    }

    @Nullable
    @Override
    public Object get(Object target, final int index) throws ObjectAccessException {
        if (!(target instanceof Map<?, ?>)) {
            throw notMapError(target);
        }
        return ((Map<?, ?>) target).get(obtainFieldName(index));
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
        return this.meta.accessor.getJavaType(index);
    }

    @Override
    public Class<?> getAccessedType() {
        return this.meta.accessor.getAccessedType();
    }

    @Override
    public boolean isWritable(int index) {
        return this.meta.accessor.isReadable(index);
    }

    @Override
    public boolean isWritable(String propertyName) {
        return this.meta.accessor.isReadable(propertyName);
    }

    @Override
    public boolean isWritable(int index, Class<?> valueType) {
        boolean match;
        try {
            match = this.meta.accessor.getJavaType(index)
                    .isAssignableFrom(valueType);
        } catch (Exception e) {
            match = false;
        }
        return match;
    }

    @Override
    public boolean isWritable(String propertyName, Class<?> valueType) {
        final int index = this.meta.accessor.getIndex(propertyName);
        return index > -1 && isWritable(index, valueType);
    }

    @SuppressWarnings("unchecked")
    @Override
    public void set(final Object target, final int index, @Nullable Object value) throws ObjectAccessException {
        if (!(target instanceof Map<?, ?>)) {
            throw notMapError(target);
        }

        final String propertyName = obtainFieldName(index);

        if (value != null && !isWritable(index, value.getClass())) {
            throw notWritable(index, propertyName);
        }

        if (value == null && target instanceof ConcurrentMap) {
            ((Map<String, Object>) target).remove(propertyName);
        } else {
            ((Map<String, Object>) target).put(propertyName, value);
        }

    }

    @SuppressWarnings("unchecked")
    @Override
    public void set(Object target, String propertyName, @Nullable Object value) throws ObjectAccessException {
        if (!(target instanceof Map<?, ?>)) {
            throw notMapError(target);
        }

        final int index = this.meta.accessor.getIndex(propertyName);

        if (index < 0) {
            throw new ObjectAccessException(String.format("property %s is not writable", propertyName));
        }

        if (value != null && !isWritable(index, value.getClass())) {
            throw notWritable(index, propertyName);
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


    private String obtainFieldName(int index) {
        final String fieldName = this.meta.indexToFieldNameMap.get(index);
        if (fieldName == null) {
            String m = String.format("index %s is not valid for accessor of %s", index,
                    this.meta.accessor.getAccessedType().getName());
            throw new ObjectAccessException(m);
        }
        return fieldName;
    }


    private ObjectAccessException notWritable(int index, String fieldName) {
        String m = String.format("field[index:%s,fieldName:%s] is not writable for %s", index,
                fieldName, ClassUtils.safeClassName(this.meta.accessor.getAccessedType().getName()));
        return new ObjectAccessException(m);
    }

    private static ObjectAccessException notMapError(Object target) {
        String m = String.format("target[%s] is not map", ClassUtils.safeClassName(target));
        return new ObjectAccessException(m);
    }


    private static RecordMeta creatPair(Class<?> recordClass) {
        final Map<Integer, String> map = new HashMap<>();
        final ObjectAccessor accessor = ObjectAccessorFactory.forPojo(recordClass);
        for (String propName : accessor.readablePropertySet()) {
            map.put(accessor.getIndex(propName), propName);
        }

        final RecordComponent[] fieldMeta = recordClass.getRecordComponents();
        final Class<?>[] paramClassArray = new Class<?>[fieldMeta.length];
        for (int i = 0; i < fieldMeta.length; i++) {
            paramClassArray[i] = fieldMeta[i].getType();
        }


        try {
            final Constructor<?> constructor;
            constructor = recordClass.getConstructor(paramClassArray);

            return new RecordMeta(accessor, fieldMeta, map, constructor);
        } catch (NoSuchMethodException e) {
            String m = String.format("recordClass[%s] not found constructor", ClassUtils.safeClassName(recordClass));
            throw new RuntimeException(m, e);
        }
    }


    private static final class RecordMeta {

        private final ObjectAccessor accessor;

        private final RecordComponent[] fieldMeta;

        private final Map<Integer, String> indexToFieldNameMap;

        private final Constructor<?> constructor;

        private RecordMeta(ObjectAccessor accessor, RecordComponent[] fieldMeta,
                           Map<Integer, String> indexToFieldNameMap, Constructor<?> constructor) {
            this.accessor = accessor;
            this.fieldMeta = fieldMeta;
            this.indexToFieldNameMap = Map.copyOf(indexToFieldNameMap);
            this.constructor = constructor;
        }

    } // Pair


}
