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

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;

final class MapWriterAccessor implements ObjectAccessor {

    static final MapWriterAccessor INSTANCE = new MapWriterAccessor();

    private MapWriterAccessor() {
    }

    @Override
    public boolean isWritable(String propertyName) {
        return true;
    }

    @Override
    public boolean isWritable(int index) {
        throw invalidIndex();
    }

    @Override
    public boolean isWritable(int index, Class<?> valueType) {
        throw invalidIndex();
    }

    @Override
    public boolean isWritable(String propertyName, Class<?> valueType) {
        //TODO currently ,always true
        return true;
    }

    @Override
    public Class<?> getJavaType(String propertyName) {
        return Object.class;
    }


    @Override
    public void set(Object target, int index, @Nullable Object value) throws ObjectAccessException {
        throw invalidIndex();
    }

    @SuppressWarnings("unchecked")
    @Override
    public void set(final Object target, final String propertyName, final @Nullable Object value)
            throws ObjectAccessException {

        if (value == null && target instanceof ConcurrentMap) {
            ((Map<String, Object>) target).remove(propertyName);
        } else {
            ((Map<String, Object>) target).put(propertyName, value);
        }

    }


    @Override
    public Set<String> writablePropertySet() {
        // map always empty
        return Set.of();
    }


    @Override
    public boolean isReadable(int index) {
        throw invalidIndex();
    }

    @Override
    public boolean isReadable(final String propertyName) {
        return true;
    }


    @Override
    public Object get(Object target, int index) throws ObjectAccessException {
        throw invalidIndex();
    }

    @SuppressWarnings("unchecked")
    @Override
    public Object get(final Object target, final String propertyName) throws ObjectAccessException {
        if (!(target instanceof Map)) {
            throw new IllegalArgumentException("target non-map");
        }
        return ((Map<String, Object>) target).get(propertyName);
    }

    @Override
    public int getIndex(String propertyName) {
        return -1;
    }

    @Override
    public Class<?> getJavaType(int index) {
        throw invalidIndex();
    }

    @Override
    public Set<String> readablePropertySet() {
        // map always empty
        return Set.of();
    }

    @Override
    public Class<?> getAccessedType() {
        return Map.class;
    }


    private static ObjectAccessException invalidIndex() {
        return new ObjectAccessException("accessor of Map don't support index");
    }


}// MapWriterAccessor
