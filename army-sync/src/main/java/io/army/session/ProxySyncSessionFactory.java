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

package io.army.session;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Objects;


non-sealed interface ProxySyncSessionFactory extends SyncSessionFactory {

    static SyncSessionFactory create(final SyncSessionFactory delegate) {
        Objects.requireNonNull(delegate, "delegate required");
        final InvocationHandler handler;
        handler = new ProxyHandler(delegate);
        return (SyncSessionFactory) Proxy.newProxyInstance(
                ProxySyncSessionFactory.class.getClassLoader(),
                new Class<?>[]{ProxySyncSessionFactory.class},
                handler);
    }


    final class ProxyHandler implements InvocationHandler {

        private final SyncSessionFactory delegate;

        private ProxyHandler(final SyncSessionFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public Object invoke(final Object proxy, final Method method, final Object[] args) throws Throwable {
            final String methodName;
            methodName = method.getName();

            final int parameterCount;
            parameterCount = method.getParameterCount();

            final Object result;
             if (parameterCount == 0 && "hashCode".equals(methodName)) {
                result = System.identityHashCode(proxy);
            } else if (parameterCount == 1 && "equals".equals(methodName)) {
                 result = proxy == args[0];
             } else if (parameterCount == 0 && "newProxy".equals(methodName)) {
                result = create(this.delegate);
            } else if (parameterCount == 0 && "unwrap".equals(methodName)) {
                result = this.delegate;
            } else if (parameterCount == 0 && "isProxy".equals(methodName)) {
                result = Boolean.TRUE;
            }  else if (parameterCount == 0 && "toString".equals(methodName)) {
                result = String.format("ProxySyncSessionFactory[%s]", this.delegate);
            } else {
                result = invokeDelegate(method, args);
            }
            return result;
        }

        private Object invokeDelegate(final Method method, final Object[] args) throws Throwable {
            final Object result;
            try {
                result = method.invoke(this.delegate, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            return result;
        }
    }
}
