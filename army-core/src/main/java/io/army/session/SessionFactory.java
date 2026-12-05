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

import io.army.codec.JsonCodec;
import io.army.codec.XmlCodec;
import io.army.dialect.Database;
import io.army.env.AllowMode;
import io.army.env.ArmyEnvironment;
import io.army.executor.ExecutorFactory;
import io.army.lang.Nullable;
import io.army.mapping.MappingEnv;
import io.army.meta.SchemaMeta;
import io.army.meta.ServerMeta;
import io.army.meta.TableMeta;
import io.army.option.Option;
import io.army.spec.CloseableSpec;
import io.army.spec.OptionSpec;

import java.time.ZoneOffset;
import java.util.Map;

/// This interface is base interface of following:
/// 
/// - {@code  io.army.sync.SyncSessionFactory}
/// - {@code io.army.reactive.ReactiveSessionFactory}
/// 
/// @since 0.6.0
public sealed interface SessionFactory extends CloseableSpec, OptionSpec permits PackageSessionFactory {

    String name();

    ArmyEnvironment environment();

    ZoneOffset zoneOffset();

    SchemaMeta configSchemaMeta();

    ServerMeta serverMeta();

    Database serverDatabase();

    Database dialectDatabase();

    JsonCodec jsonCodec();

    XmlCodec xmlCodec();

    MappingEnv mappingEnv();

    Map<Class<?>, TableMeta<?>> tableMap();

    @Nullable
    <T> TableMeta<T> getTable(Class<T> domainClass);

    AllowMode visibleMode();

    AllowMode queryInsertMode();

    /// See {@link ExecutorFactory#driverSpiName()}
    String driverSpiName();


    boolean isSupportSavePoints();

    /// @see ExecutorFactory#isResultItemDriverSpi()
    boolean isResultItemDriverSpi();


    boolean isReadonly();


    boolean isReactive();

    boolean isSync();


    /// Create a lightweight identity wrapper of this factory.
    ///
    /// The returned instance implements `SessionFactory`, delegates all operations to
    /// this factory and uses identity semantics for `hashCode` / `equals`.
    ///
    /// @return a new wrapper factory
    /// @since 0.6.8
    SessionFactory newWrapper();

    /// Return the original factory of this wrapper.
    ///
    /// @return the original factory; if this factory is not a wrapper, returns itself
    /// @since 0.6.8
    SessionFactory unwrap();

    /// Return whether this factory is a wrapper created by {@link #newWrapper()}.
    ///
    /// @return `true` for a wrapper, `false` otherwise
    /// @since 0.6.8
    boolean isWrapper();


    interface SessionBuilderSpec<B, R> {

        B name(@Nullable String name);

        /// Optional,default is {@link SessionFactory#isReadonly()}
        B readonly(boolean readonly);

        B allowQueryInsert(boolean allow);

        B visibleMode(Visible visible);

        <T> B dataSourceOption(Option<T> option, @Nullable T value);

        R build();

    }


}
