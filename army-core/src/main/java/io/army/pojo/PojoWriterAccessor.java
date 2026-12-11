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

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class PojoWriterAccessor implements ObjectAccessor {

    private final Class<?> pojoClass;

    private final Map<String, Integer> nameToIndexMap;

    private final Class<?>[] classArray;

    private final ValueReader[] readerArray;

    private final ValueWriter[] writeArray;

    private final boolean setterAndGetterMatch;

    PojoWriterAccessor(Class<?> pojoClass, Map<String, Integer> nameToIndexMap,
                       Class<?>[] classArray, ValueReader[] readerArray,
                       ValueWriter[] writeArray, boolean setterAndGetterMatch) {
        this.pojoClass = pojoClass;
        this.nameToIndexMap = Map.copyOf(nameToIndexMap);
        this.classArray = classArray;
        this.readerArray = readerArray;
        this.writeArray = writeArray;
        this.setterAndGetterMatch = setterAndGetterMatch;
    }


    @Override
    public int getIndex(String propertyName) {
        final Integer index;
        index = this.nameToIndexMap.get(propertyName);
        return index == null ? -1 : index;
    }

    @Override
    public boolean isReadable(String propertyName) {
        final Integer index;
        index = this.nameToIndexMap.get(propertyName);
        return index != null && this.readerArray[index] != null;
    }

    @Override
    public boolean isReadable(int index) {
        return index > -1 && index < this.readerArray.length && this.readerArray[index] != null;
    }

    @Nullable
    @Override
    public Object get(Object target, final int index) throws ObjectAccessException {
        final ValueReader[] readerArray = this.readerArray;
        if (index < 0 || index >= readerArray.length) {
            throw invalidIndex(index);
        }
        final ValueReader accessor = readerArray[index];
        if (accessor == null) {
            String m = String.format("index[%s] is not readable for %s", index, this.pojoClass.getName());
            throw new ObjectAccessException(m);
        }
        try {
            return accessor.get(target);
        } catch (Exception e) {
            throw accessError(index, e);
        }
    }

    @Nullable
    @Override
    public Object get(final Object target, final String propertyName) throws ObjectAccessException {
        final ValueReader accessor;
        accessor = this.readerArray[safeIndex(propertyName)];
        if (accessor == null) {
            String m = String.format("%s.%s isn't readable", this.pojoClass.getName(), propertyName);
            throw new ObjectAccessException(m);
        }
        try {
            return accessor.get(target);
        } catch (Exception e) {
            throw ObjectAccessorFactory.accessError(this.pojoClass, propertyName, e);
        }
    }

    @Override
    public Set<String> readablePropertySet() {
        if (this.setterAndGetterMatch) {
            return this.nameToIndexMap.keySet();
        }
        final Map<String, Integer> nameToIndexMap = this.nameToIndexMap;
        final ValueReader[] readerArray = this.readerArray;
        final Set<String> nameSet = new HashSet<>((int) (readerArray.length / 0.75f));
        for (Map.Entry<String, Integer> e : nameToIndexMap.entrySet()) {
            if (readerArray[e.getValue()] != null) {
                nameSet.add(e.getKey());
            }
        }
        return Collections.unmodifiableSet(nameSet);
    }

    @Override
    public Class<?> getJavaType(String propertyName) {
        return this.classArray[safeIndex(propertyName)];
    }

    @Override
    public Class<?> getJavaType(final int index) {
        if (index < 0 || index >= this.classArray.length) {
            throw invalidIndex(index);
        }
        return this.classArray[index];
    }

    @Override
    public Class<?> getAccessedType() {
        return this.pojoClass;
    }

    @Override
    public boolean isWritable(int index) {
        return index > -1 && index < this.writeArray.length && this.writeArray[index] != null;
    }

    @Override
    public boolean isWritable(String propertyName) {
        final Integer index;
        index = this.nameToIndexMap.get(propertyName);
        return index != null && this.writeArray[index] != null;
    }

    @Override
    public boolean isWritable(final int index, Class<?> valueType) {
        if (index < 0 || index >= this.writeArray.length || this.writeArray[index] == null) {
            return false;
        }
        return ClassUtils.isAssignableFrom(this.classArray[index], valueType);
    }

    @Override
    public boolean isWritable(String propertyName, Class<?> valueType) {
        final Integer index;
        index = this.nameToIndexMap.get(propertyName);
        return index != null
                && this.writeArray[index] != null
                && ClassUtils.isAssignableFrom(this.classArray[index], valueType);
    }


    @Override
    public void set(Object target, int index, @Nullable Object value) throws ObjectAccessException {
        final ValueWriter[] writeArray = this.writeArray;
        if (index < 0 || index >= writeArray.length) {
            throw invalidIndex(index);
        }
        final ValueWriter accessor = writeArray[index];
        if (accessor == null) {
            String m = String.format("index[%s] isn't writeable for %s", index, this.pojoClass.getName());
            throw new ObjectAccessException(m);
        }
        try {
            accessor.set(target, value);
        } catch (Exception e) {
            throw accessError(index, e);
        }
    }

    @Override
    public void set(final Object target, final String propertyName, final @Nullable Object value)
            throws ObjectAccessException {

        final ValueWriter accessor;
        accessor = this.writeArray[safeIndex(propertyName)];
        if (accessor == null) {
            String m = String.format("%s.%s isn't writable", this.pojoClass.getName(), propertyName);
            throw new ObjectAccessException(m);
        }
        try {
            accessor.set(target, value);
        } catch (Exception e) {
            throw ObjectAccessorFactory.accessError(this.pojoClass, propertyName, e);
        }
    }


    @Override
    public Set<String> writablePropertySet() {

        if (this.setterAndGetterMatch) {
            return this.nameToIndexMap.keySet();
        }
        final ValueWriter[] writeArray = this.writeArray;
        final Map<String, Integer> nameToIndexMap = this.nameToIndexMap;
        final Set<String> nameSet = new HashSet<>((int) (writeArray.length / 0.75f));
        for (Map.Entry<String, Integer> e : nameToIndexMap.entrySet()) {
            if (writeArray[e.getValue()] != null) {
                nameSet.add(e.getKey());
            }
        }
        return Collections.unmodifiableSet(nameSet);
    }

    @Override
    public String toString() {
        return String.format("%s of %s.", ObjectAccessor.class.getName(), this.pojoClass.getName());
    }

    private int safeIndex(String propertyName) {
        final Integer index;
        index = this.nameToIndexMap.get(propertyName);
        if (index == null) {
            throw ObjectAccessorFactory.invalidProperty(this.pojoClass, propertyName);
        }
        return index;
    }

    private ObjectAccessException invalidIndex(int index) {
        final Class<?> beanClass = this.pojoClass;
        String m = String.format("%s is invalid index for %s", index, beanClass.getName());
        return new ObjectAccessException(m);
    }


    private ObjectAccessException accessError(int index, Throwable cause) {
        final Class<?> beanClass = this.pojoClass;
        final String m;
        m = String.format("index[%s] of %s access occur error.", index, beanClass.getName());
        return new ObjectAccessException(m, cause);
    }


}//BeanWriterAccessor
