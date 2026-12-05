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
import io.army.lang.Nullable;
import io.army.mapping.MappingEnv;
import io.army.meta.SchemaMeta;
import io.army.meta.ServerMeta;
import io.army.meta.TableMeta;
import io.army.option.Option;
import io.army.util._StringUtils;

import java.io.*;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;

/// # SyncSessionFactoryWrapper
///
/// A lightweight, identity-based wrapper of a [SyncSessionFactory], created only by
/// [SyncSessionFactory#newWrapper()].
///
/// ## Why a wrapper
///
/// Transaction managers cannot bind their sessions under the original factory: a local
/// transaction manager and an RM/XA transaction manager for the same database must keep
/// independent thread-bound resources in `TransactionSynchronizationManager`.
/// A wrapper gives each manager its own binding key.
///
/// A JDK dynamic proxy can serve the same purpose, but every call goes through reflection.
/// This class delegates directly, so resource lookup (`hashCode` / `equals` / `getResource`)
/// stays cheap.
///
/// ## Identity semantics
///
/// - [Object#equals(Object)] compares by identity, never by the delegate.
/// - [Object#hashCode()] returns `System.identityHashCode(this)`.
/// - [SyncSessionFactory#unwrap()] returns the original factory.
/// - [SyncSessionFactory#newWrapper()] creates another wrapper of the original factory.
///
/// The wrapper is package-private, neither cloneable nor serializable.
///
/// @see SyncSessionFactory#newWrapper()
/// @since 0.6.8
final class SyncSessionFactoryWrapper implements SyncSessionFactory {

    /// Create a wrapper for the given factory.
    ///
    /// @see SyncSessionFactory#newWrapper()
    static SyncSessionFactory create(final SyncSessionFactory delegate) {
        Objects.requireNonNull(delegate, "delegate required");
        return new SyncSessionFactoryWrapper(delegate);
    }

    private final SyncSessionFactory delegate;

    /// private constructor
    private SyncSessionFactoryWrapper(final SyncSessionFactory delegate) {
        this.delegate = delegate;
    }


    @Override
    public String name() {
        return this.delegate.name();
    }

    @Override
    public ArmyEnvironment environment() {
        return this.delegate.environment();
    }

    @Override
    public ZoneOffset zoneOffset() {
        return this.delegate.zoneOffset();
    }

    @Override
    public SchemaMeta configSchemaMeta() {
        return this.delegate.configSchemaMeta();
    }

    @Override
    public ServerMeta serverMeta() {
        return this.delegate.serverMeta();
    }

    @Override
    public Database serverDatabase() {
        return this.delegate.serverDatabase();
    }

    @Override
    public Database dialectDatabase() {
        return this.delegate.dialectDatabase();
    }

    @Override
    public JsonCodec jsonCodec() {
        return this.delegate.jsonCodec();
    }

    @Override
    public XmlCodec xmlCodec() {
        return this.delegate.xmlCodec();
    }

    @Override
    public MappingEnv mappingEnv() {
        return this.delegate.mappingEnv();
    }

    @Override
    public Map<Class<?>, TableMeta<?>> tableMap() {
        return this.delegate.tableMap();
    }

    @Nullable
    @Override
    public <T> TableMeta<T> getTable(Class<T> domainClass) {
        return this.delegate.getTable(domainClass);
    }

    @Override
    public AllowMode visibleMode() {
        return this.delegate.visibleMode();
    }

    @Override
    public AllowMode queryInsertMode() {
        return this.delegate.queryInsertMode();
    }

    @Override
    public String driverSpiName() {
        return this.delegate.driverSpiName();
    }

    @Override
    public boolean isSupportSavePoints() {
        return this.delegate.isSupportSavePoints();
    }

    @Override
    public boolean isResultItemDriverSpi() {
        return this.delegate.isResultItemDriverSpi();
    }

    @Override
    public boolean isReadonly() {
        return this.delegate.isReadonly();
    }

    @Override
    public boolean isReactive() {
        return false;
    }

    @Override
    public boolean isSync() {
        return true;
    }

    @Override
    public SyncLocalSession localSession() {
        return this.delegate.localSession();
    }

    @Override
    public SyncLocalSession localSession(@Nullable String name, boolean readOnly) {
        return this.delegate.localSession(name, readOnly);
    }

    @Override
    public SyncRmSession rmSession() {
        return this.delegate.rmSession();
    }

    @Override
    public SyncRmSession rmSession(@Nullable String name, boolean readOnly) {
        return this.delegate.rmSession(name, readOnly);
    }

    @Override
    public LocalSessionBuilder localBuilder() {
        return this.delegate.localBuilder();
    }

    @Override
    public RmSessionBuilder rmBuilder() {
        return this.delegate.rmBuilder();
    }

    @Override
    public SyncSessionFactory newWrapper() {
        return create(this.delegate);
    }

    @Override
    public SyncSessionFactory unwrap() {
        return this.delegate;
    }

    @Override
    public boolean isWrapper() {
        return true;
    }

    @Nullable
    @Override
    public <T> T valueOf(Option<T> option) {
        return this.delegate.valueOf(option);
    }

    @Override
    public boolean isClosed() {
        return this.delegate.isClosed();
    }

    @Override
    public void close() throws SessionFactoryException {
        this.delegate.close();
    }


    /*-------------------below object methods -------------------*/

    @Override
    public int hashCode() {
        return System.identityHashCode(this);
    }

    @Override
    public boolean equals(Object obj) {
        return obj == this;
    }

    /// Throws CloneNotSupportedException. This guarantees that
    /// SyncSessionFactoryWrapper is never cloned.
    ///
    /// @return (never returns)
    @Override
    protected Object clone() throws CloneNotSupportedException {
        throw new CloneNotSupportedException();
    }

    @Override
    public String toString() {
        return _StringUtils.builder(80)
                .append(getClass().getName())
                .append("[delegate:")
                .append(this.delegate)
                .append(",hash:")
                .append(System.identityHashCode(this))
                .append(']')
                .toString();
    }

    /// prevent serialization
    @SuppressWarnings("unused")
    private void writeObject(final ObjectOutputStream out) throws IOException {
        throw new NotSerializableException(SyncSessionFactoryWrapper.class.getName());
    }

    /// prevent deserialization
    @SuppressWarnings("unused")
    private void readObject(final ObjectInputStream in) throws IOException {
        throw new InvalidObjectException(
                String.format("can't deserialize %s", SyncSessionFactoryWrapper.class.getName()));
    }

}
