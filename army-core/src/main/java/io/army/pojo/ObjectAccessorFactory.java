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


import io.army.util.ClassUtils;
import io.army.util.FuncClassValue;
import io.army.util._Collections;

import java.lang.invoke.*;
import java.lang.reflect.*;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/// Factory for creating type-safe object accessors for POJOs and maps.
///
/// @since 0.6.0
public abstract class ObjectAccessorFactory {

    private ObjectAccessorFactory() {
        throw new UnsupportedOperationException();
    }


    public static final ObjectAccessor MAP_ACCESSOR = MapWriterAccessor.INSTANCE;

    private static final ClassValue<ObjectAccessor> ACCESSOR_CACHE = FuncClassValue.create(ObjectAccessorFactory::createObjectAccessor);

    private static final ClassValue<Supplier<?>> CONSTRUCTOR_CACHE = FuncClassValue.create(ObjectAccessorFactory::createPojoConstructor);


    public static ObjectAccessor forPojo(Class<?> pojoClass) {
        if (pojoClass.isRecord()) {
            String m = String.format("%s not pojo", pojoClass.getName());
            throw new IllegalArgumentException(m);
        }
        return ACCESSOR_CACHE.get(pojoClass);
    }

    public static RecordAccessor forRecord(Class<?> recordClass) {
        if (!recordClass.isRecord()) {
            String m = String.format("%s not record", recordClass.getName());
            throw new IllegalArgumentException(m);
        }
        return (RecordAccessor) ACCESSOR_CACHE.get(recordClass);
    }


    public static ObjectAccessor fromInstance(final Object instance) {
        final ObjectAccessor accessor;
        if (instance instanceof Map) {
            accessor = MAP_ACCESSOR;
        } else {
            accessor = forPojo(instance.getClass());
        }
        return accessor;
    }

    @SuppressWarnings("unchecked")
    public static <T> Supplier<T> pojoConstructor(Class<T> beanClass) {
        return (Supplier<T>) CONSTRUCTOR_CACHE.get(beanClass);
    }


    private static ObjectAccessor createMethodAccessors(final Class<?> beanClass) {
        final Map<String, ValueReader> readerMap = _Collections.hashMap();
        final Map<String, ValueWriter> writerMap = _Collections.hashMap();

        final Map<String, Class<?>> fieldTypeMap = _Collections.hashMap();

        try {
            final MethodHandles.Lookup lookup = MethodHandles.lookup();

            MethodHandle handle;
            CallSite site;
            String fieldName, methodName;
            int modifiers;
            ValueReader readAccessor;
            ValueWriter writeAccessor;
            Class<?> oldFieldType, fieldType;
            boolean writerMethod;
            int minLength, minusOne;
            for (Class<?> clazz = beanClass; clazz != Object.class; clazz = clazz.getSuperclass()) {
                for (Method method : clazz.getDeclaredMethods()) {
                    if (method.isBridge()) {
                        continue;
                    }
                    modifiers = method.getModifiers();
                    if (!Modifier.isPublic(modifiers)
                            || Modifier.isStatic(modifiers)) {
                        continue;
                    }

                    methodName = method.getName();
                    if (methodName.startsWith("set")) {
                        minLength = 4;
                        if (method.getParameterCount() != 1 || methodName.length() < 4) {
                            continue;
                        }
                        writerMethod = true;
                    } else if (methodName.startsWith("get")) {
                        minLength = 4;
                        if (method.getParameterCount() != 0
                                || method.getReturnType() == void.class
                                || methodName.length() < 4) {
                            continue;
                        }
                        writerMethod = false;
                    } else if (methodName.startsWith("is")) {
                        minLength = 3;
                        if (method.getParameterCount() != 0 || method.getReturnType() != boolean.class
                                || methodName.length() < 3) {
                            continue;
                        }
                        writerMethod = false;
                    } else {
                        continue;
                    }

                    minusOne = minLength - 1;
                    if (methodName.length() == minLength) {
                        fieldName = String.valueOf(Character.toLowerCase(methodName.charAt(minusOne)));
                    } else if (Character.isUpperCase(methodName.charAt(minLength))) {
                        fieldName = methodName.substring(minusOne);
                    } else {
                        fieldName = Character.toLowerCase(methodName.charAt(minusOne)) + methodName.substring(minLength);
                    }

                    handle = lookup.unreflect(method);

                    if (writerMethod && !writerMap.containsKey(fieldName)) {
                        fieldType = method.getParameterTypes()[0];

                        site = LambdaMetafactory.metafactory(
                                lookup,
                                "set",
                                MethodType.methodType(ValueWriter.class),
                                MethodType.methodType(void.class, Object.class, Object.class),
                                handle,
                                MethodType.methodType(void.class, beanClass, ClassUtils.wrapperClassIfNeed(fieldType))
                        );
                        writeAccessor = (ValueWriter) site.getTarget().invokeExact();
                        writerMap.putIfAbsent(fieldName, writeAccessor);
                    } else if (!writerMethod && !readerMap.containsKey(fieldName)) {
                        fieldType = method.getReturnType();

                        site = LambdaMetafactory.metafactory(
                                lookup,
                                "get",
                                MethodType.methodType(ValueReader.class),
                                MethodType.methodType(Object.class, Object.class),
                                handle,
                                MethodType.methodType(fieldType, beanClass)
                        );
                        readAccessor = (ValueReader) site.getTarget().invokeExact();
                        readerMap.putIfAbsent(fieldName, readAccessor);
                    } else {
                        continue;
                    }

                    oldFieldType = fieldTypeMap.putIfAbsent(fieldName, fieldType);
                    if (oldFieldType != null && oldFieldType != fieldType) {
                        String m = String.format("%s.%s setter and getter not match", beanClass.getName(), fieldName);
                        throw new ObjectAccessException(m);
                    }


                } // method loop

            } // class loop

        } catch (ObjectAccessException e) {
            throw e;
        } catch (Throwable e) {
            throw new ObjectAccessException(e);
        }
        return createObjectAccessor(beanClass, fieldTypeMap, readerMap, writerMap);
    }


    private static ObjectAccessor createFieldAccessorPair(final Class<?> beanClass) {
        final Map<String, ValueWriter> writerMap = _Collections.hashMap();
        final Map<String, ValueReader> readerMap = _Collections.hashMap();

        final Map<String, Class<?>> fieldTypeMap = _Collections.hashMap();

        try {
            final MethodHandles.Lookup lookup = MethodHandles.lookup();

            int modifiers;
            String fieldName;
            ValueReader fieldReader;
            ValueWriter fieldWriter;
            VarHandle handle;
            for (Class<?> clazz = beanClass; clazz != Object.class; clazz = clazz.getSuperclass()) {
                if (!FieldAccessPojo.class.isAssignableFrom(clazz)) {
                    break;
                }
                for (Field field : clazz.getDeclaredFields()) {
                    modifiers = field.getModifiers();
                    if (!Modifier.isPublic(modifiers)
                            || Modifier.isStatic(modifiers)) {
                        continue;
                    }
                    fieldName = field.getName();

                    handle = lookup.unreflectVarHandle(field);

                    fieldReader = handle::get;
                    readerMap.putIfAbsent(fieldName, fieldReader);

                    fieldWriter = handle::set;
                    writerMap.putIfAbsent(fieldName, fieldWriter);

                    fieldTypeMap.putIfAbsent(fieldName, field.getType());
                }

            }
        } catch (Throwable e) {
            throw new ObjectAccessException(e);
        }
        return createObjectAccessor(beanClass, fieldTypeMap, readerMap, writerMap);
    }


    private static RecordAccessor createRecordAccessor(final Class<?> recordClass) {
        final Map<String, ValueReader> readerMap = _Collections.hashMap();

        final Map<String, Class<?>> fieldTypeMap = _Collections.hashMap();

        try {
            final MethodHandles.Lookup lookup = MethodHandles.lookup();

            MethodHandle handle;
            CallSite site;
            String fieldName;
            ValueReader readAccessor;
            Class<?> fieldType;
            Method accessorMethod;

            for (RecordComponent field : recordClass.getRecordComponents()) {
                fieldName = field.getName();
                fieldType = field.getType();

                fieldTypeMap.putIfAbsent(fieldName, fieldType);

                accessorMethod = field.getAccessor();

                handle = lookup.unreflect(accessorMethod);

                site = LambdaMetafactory.metafactory(
                        lookup,
                        "get",
                        MethodType.methodType(ValueReader.class),
                        MethodType.methodType(Object.class, Object.class),
                        handle,
                        MethodType.methodType(fieldType, recordClass)
                );

                readAccessor = (ValueReader) site.getTarget().invokeExact();
                readerMap.putIfAbsent(fieldName, readAccessor);

            } // loop


        } catch (ObjectAccessException e) {
            throw e;
        } catch (Throwable e) {
            throw new ObjectAccessException(e);
        }
        return RecordWriteAccessor.createRecordAccessor(recordClass, fieldTypeMap, readerMap);
    }


    private static ObjectAccessor createObjectAccessor(final Class<?> beanClass, Map<String, Class<?>> fieldTypeMap,
                                                       final Map<String, ValueReader> readerMap,
                                                       final Map<String, ValueWriter> writerMap) {

        final Set<String> nameSet = _Collections.hashSetForSize(readerMap.size());
        nameSet.addAll(readerMap.keySet());
        nameSet.addAll(writerMap.keySet());

        final int nameCount = nameSet.size();
        final Map<String, Integer> nameToIndexMap = _Collections.hashMapForSize(nameCount);
        final Class<?>[] classArray = new Class<?>[nameCount];
        final ValueReader[] readerArray = new ValueReader[nameCount];
        final ValueWriter[] writeArray = new ValueWriter[nameCount];

        int index = 0;
        boolean setterAndGetterMatch = true;
        ValueReader reader;
        ValueWriter writer;
        Class<?> type;
        for (String name : nameSet) {

            nameToIndexMap.put(name, index);

            type = fieldTypeMap.get(name);
            assert type != null;
            classArray[index] = type;

            reader = readerMap.get(name);
            writer = writerMap.get(name);

            if (reader == null || writer == null) {
                setterAndGetterMatch = false;
            }
            readerArray[index] = reader;
            writeArray[index] = writer;

            index++;
        }

        assert index == nameCount;
        return new PojoWriterAccessor(beanClass, nameToIndexMap, classArray, readerArray, writeArray, setterAndGetterMatch);
    }

    private static ObjectAccessor createObjectAccessor(final Class<?> type) {
        final ObjectAccessor accessor;
        if (type.isRecord()) {
            accessor = createRecordAccessor(type);
        } else if (FieldAccessPojo.class.isAssignableFrom(type)) {
            accessor = createFieldAccessorPair(type);
        } else {
            accessor = createMethodAccessors(type);
        }
        return accessor;
    }

    private static <T> Supplier<?> createPojoConstructor(final Class<T> type) {
        final Constructor<?> constructor;
        try {
            constructor = type.getConstructor();
        } catch (NoSuchMethodException e) {
            String m = String.format("%s no default Constructor.", type.getName());
            throw new ObjectAccessException(m, e);
        }

        try {
            final MethodHandles.Lookup lookup = MethodHandles.lookup();
            final MethodHandle mh = lookup.unreflectConstructor(constructor);
            final CallSite site = LambdaMetafactory.metafactory(
                    lookup,
                    "get",
                    MethodType.methodType(Supplier.class),
                    MethodType.methodType(Object.class),
                    mh,
                    MethodType.methodType(type)
            );

            return (Supplier<?>) site.getTarget().invokeExact();
        } catch (Throwable e) {
            String m = String.format("%s constructor LambdaMetafactory error.", type.getName());
            throw new ObjectAccessException(m, e);
        }

    } // createPojoConstructor


    static ObjectAccessException accessError(Class<?> objectClass, String propertyName, Throwable cause) {
        final String m;
        m = String.format("%s property of %s access occur error.", propertyName, objectClass.getName());
        return new ObjectAccessException(m, cause);
    }

    static InvalidPropertyException invalidProperty(Class<?> objectClass, String propertyName) {
        String m = String.format("%s is invalid property for %s", propertyName, objectClass.getName());
        return new InvalidPropertyException(m, objectClass, propertyName);
    }


}
