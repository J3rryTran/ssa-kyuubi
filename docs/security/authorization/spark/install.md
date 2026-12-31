<!--
- Licensed to the Apache Software Foundation (ASF) under one or more
- contributor license agreements.  See the NOTICE file distributed with
- this work for additional information regarding copyright ownership.
- The ASF licenses this file to You under the Apache License, Version 2.0
- (the "License"); you may not use this file except in compliance with
- the License.  You may obtain a copy of the License at
-
-   http://www.apache.org/licenses/LICENSE-2.0
-
- Unless required by applicable law or agreed to in writing, software
- distributed under the License is distributed on an "AS IS" BASIS,
- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
- See the License for the specific language governing permissions and
- limitations under the License.
-->

# Installing and Configuring Kyuubi Spark AuthZ Plugin

## Pre-install

- [Apache Ranger](https://ranger.apache.org/)

  This plugin works as a ranger rest client with Apache Ranger Admin server to do privilege check.
  Thus, a ranger server need to be installed ahead and available to use.

- Building(optional)

  If your Ranger Admin or Spark distribution is not compatible with the official pre-built [artifact](https://mvnrepository.com/artifact/org.apache.kyuubi/kyuubi-spark-authz) in maven central.
  You need to [build](build.md) the plugin targeting the spark/ranger you are using by yourself.

## Install

Use either the shaded jar `kyuubi-spark-authz-shaded_*.jar` or the `kyuubi-spark-authz_*.jar` with its transitive dependencies available for spark runtime classpath, such as
- Copied to `$SPARK_HOME/jars`, or
- Specified to `spark.jars` configuration

## Configure

### Settings for Connecting Ranger Admin

#### ranger-spark-security.xml

- Create `ranger-spark-security.xml` in `$SPARK_HOME/conf` and add the following configurations
  for pointing to the right Ranger admin server.

```xml
<configuration>
    <property>
        <name>ranger.plugin.spark.policy.rest.url</name>
        <value>ranger admin address like http://ranger-admin.org:6080</value>
    </property>

    <property>
        <name>ranger.plugin.spark.service.name</name>
        <value>a ranger hive service name</value>
    </property>

    <property>
        <name>ranger.plugin.spark.policy.cache.dir</name>
        <value>./a ranger hive service name/policycache</value>
    </property>

    <property>
        <name>ranger.plugin.spark.policy.pollIntervalMs</name>
        <value>5000</value>
    </property>

    <property>
        <name>ranger.plugin.spark.policy.source.impl</name>
        <value>org.apache.ranger.admin.client.RangerAdminRESTClient</value>
    </property>

</configuration>
```

##### Using Macros in Row Level Filters

Macros are now supported for using user/group/tag in row filter expressions, introduced in [Ranger 2.3](https://cwiki.apache.org/confluence/display/RANGER/Apache+Ranger+2.3.0+-+Release+Notes). This feature helps significantly simplify row filter expressions by using user/group/tag's attributes instead of explicit conditions. Considering a user with an attribute `born_city` of value `Guangzhou `, the row filter condition as `city='${{USER.born_city}}'` will be transformed to `city='Guangzhou'` in execution plan. More supported macros and usage refer to [RANGER-3605](https://issues.apache.org/jira/browse/RANGER-3605) and [RANGER-3550](https://issues.apache.org/jira/browse/RANGER-3550). Add the following configs to `ranger-spark-security.xml` to enable UserStore Enricher required by macros.

```xml
    <property>
        <name>ranger.plugin.spark.enable.implicit.userstore.enricher</name>
        <value>true</value>
        <description>Enable UserStoreEnricher for fetching user and group attributes if using macros or scripts in row-filters since Ranger 2.3</description>
    </property>

    <property>
        <name>ranger.plugin.hive.policy.cache.dir</name>
        <value>./a ranger hive service name/policycache</value>
        <description>As Authz plugin reuses hive service def, a policy cache path is required for caching UserStore and Tags for "hive" service def, while "ranger.plugin.spark.policy.cache.dir config" is the path for caching policies in service. </description>
    </property>    
```

##### Showing all disallowed privileges

By default, Authz plugin checks required privileges one by one and throw the first unsatisfied privilege in exception. By setting `ranger.plugin.spark.authorize.in.single.call` to `true`, Authz plugin executes access checks in single call and throws all disallowed privileges in exception message.

```xml
<property>
    <name>ranger.plugin.spark.authorize.in.single.call</name>
    <value>true</value>
    <description>Enable access checks in single call with all disallowed privileges thrown in exception. Default value is false.</description>
</property>
```

#### ranger-spark-audit.xml

Create `ranger-spark-audit.xml` in `$SPARK_HOME/conf` and add the following configurations
to enable/disable auditing.

```xml
<configuration>

    <property>
        <name>xasecure.audit.is.enabled</name>
        <value>true</value>
    </property>

    <property>
        <name>xasecure.audit.destination.db</name>
        <value>false</value>
    </property>

    <property>
        <name>xasecure.audit.destination.db.jdbc.driver</name>
        <value>com.mysql.jdbc.Driver</value>
    </property>

    <property>
        <name>xasecure.audit.destination.db.jdbc.url</name>
        <value>jdbc:mysql://10.171.161.78/ranger</value>
    </property>

    <property>
        <name>xasecure.audit.destination.db.password</name>
        <value>rangeradmin</value>
    </property>

    <property>
        <name>xasecure.audit.destination.db.user</name>
        <value>rangeradmin</value>
    </property>

</configuration>
```

### Settings for Spark Session Extensions

Add `org.apache.kyuubi.plugin.spark.authz.ranger.RangerSparkExtension` to the spark configuration `spark.sql.extensions`.

```properties
spark.sql.extensions=org.apache.kyuubi.plugin.spark.authz.ranger.RangerSparkExtension
```

### Using a StarRocks Ranger Service

The plugin uses the existing Spark/Hive-compatible Ranger behavior by default. To reuse a
catalog-aware StarRocks service, select the StarRocks profile in the Spark configuration:

```properties
spark.kyuubi.authz.ranger.service.type=starrocks
spark.kyuubi.authz.ranger.starrocks.default.catalog=default_catalog
spark.kyuubi.authz.ranger.starrocks.catalog.mapping=iceberg_prod=lakehouse,spark_catalog=default_catalog
```

The default catalog is used when Spark cannot supply a catalog, and for Spark's session catalog
`spark_catalog` unless `catalog.mapping` maps it explicitly, so that v1 tables (which carry no
catalog) and v2 plans over the session catalog resolve to the same StarRocks catalog. Any other
named catalog that is not present in `catalog.mapping` is passed to Ranger unchanged.

Create `ranger-starrocks-security.xml` in `$SPARK_HOME/conf`. It uses the same settings as
`ranger-spark-security.xml`, under the `ranger.plugin.starrocks` namespace:

```xml
<configuration>
    <property>
        <name>ranger.plugin.starrocks.policy.rest.url</name>
        <value>http://ranger-admin.org:6080</value>
    </property>
    <property>
        <name>ranger.plugin.starrocks.service.name</name>
        <value>an existing Ranger StarRocks service name</value>
    </property>
    <property>
        <name>ranger.plugin.starrocks.policy.cache.dir</name>
        <value>./a ranger StarRocks service name/policycache</value>
    </property>
    <property>
        <name>ranger.plugin.starrocks.policy.source.impl</name>
        <value>org.apache.ranger.admin.client.RangerAdminRESTClient</value>
    </property>
</configuration>
```

The Ranger service must use the StarRocks service definition and its hierarchy
`catalog -> database -> table -> column`; `catalog` is mandatory. Views and functions are checked
against the native `view` and `function` resources. The plugin validates the live service
definition during startup and fails if the required resources or access types are missing.

The optional single-call and Ranger UserStore settings also use this namespace:

```properties
ranger.plugin.starrocks.authorize.in.single.call=true
ranger.plugin.starrocks.use.usergroups.from.userstore.enabled=true
```

Spark statements map to StarRocks privileges as follows:

| Spark statement | Resource | Access type |
|---|---|---|
| `SELECT`, `DESCRIBE`, `SHOW CREATE TABLE`, `SHOW COLUMNS`, `SHOW PARTITIONS`, `ANALYZE` | table or column | `select` |
| `INSERT`, `INSERT OVERWRITE`, `LOAD DATA` | table | `insert` |
| `UPDATE`, `TRUNCATE` | table | `update` |
| `DELETE` | table | `delete` |
| `CREATE DATABASE` | catalog | `create database` |
| `CREATE TABLE`, `CREATE TABLE AS SELECT` / `CREATE VIEW` / `CREATE FUNCTION` | database | `create table` / `create view` / `create function` |
| `ALTER DATABASE` / `ALTER TABLE` / `ALTER VIEW` | database / table / view | `alter` |
| `DROP DATABASE` / `TABLE` / `VIEW` / `FUNCTION` | same object | `drop` |
| Calling a function, `DESCRIBE FUNCTION` | function | `usage` |
| `SHOW DATABASES`, `SHOW TABLES`, `USE`, `SHOW FUNCTIONS` | database / function | any access |

StarRocks mode fails closed for Spark URI/path privileges, `ADD JAR`/`ADD FILE`, index operations,
`RELOAD FUNCTION`, and materialized-view operations that cannot be represented by the supported
privilege objects. These fail with `Unsupported authorization operation [<op>] for Ranger service
type [starrocks]`.
