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

public interface RecordWriteAccessor extends ObjectAccessor {

    /// @throws ObjectAccessException always throw,do not support index
    @Override
    boolean isReadable(int index);

    /// @throws ObjectAccessException always throw,do not support index
    @Override
    Class<?> getJavaType(int index);

    /// @throws ObjectAccessException always throw,do not support index
    @Nullable
    @Override
    Object get(Object target, int index) throws ObjectAccessException;

    /// @throws ObjectAccessException always throw,do not support index
    @Override
    boolean isWritable(int index);

    /// @throws ObjectAccessException always throw,do not support index
    @Override
    boolean isWritable(int index, Class<?> valueType);

    /// @throws ObjectAccessException always throw,do not support index
    @Override
    void set(Object target, int index, @Nullable Object value) throws ObjectAccessException;

    Record createRecord(Map<String, ?> fieldToMap);

    static RecordWriteAccessor build(Class<?> recordClass) {
        return RecordWriteAccessorImpl.createRecordWriteAccessor(recordClass);
    }
}
