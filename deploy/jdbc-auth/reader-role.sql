-- Licensed to the Apache Software Foundation (ASF) under one or more
-- contributor license agreements.  See the NOTICE file distributed with
-- this work for additional information regarding copyright ownership.
-- The ASF licenses this file to You under the Apache License, Version 2.0
-- (the "License"); you may not use this file except in compliance with
-- the License.  You may obtain a copy of the License at
--
--    http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing, software
-- distributed under the License is distributed on an "AS IS" BASIS,
-- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
-- See the License for the specific language governing permissions and
-- limitations under the License.

-- Initial creation is NOLOGIN; DB password setup is a separate operator action.
DO $reader$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'kyuubi_auth_reader') THEN
        CREATE ROLE kyuubi_auth_reader
            NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
            NOREPLICATION NOBYPASSRLS NOINHERIT;
        COMMENT ON ROLE kyuubi_auth_reader IS 'kyuubi-jdbc-auth-reader-v1';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_roles
        WHERE rolname = 'kyuubi_auth_reader'
          AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls
               OR rolinherit OR shobj_description(oid, 'pg_authid')
                   IS DISTINCT FROM 'kyuubi-jdbc-auth-reader-v1')
    ) OR EXISTS (
        SELECT 1 FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.member
        WHERE r.rolname = 'kyuubi_auth_reader'
    ) THEN
        RAISE EXCEPTION 'Refusing to reuse an unmanaged or privileged auth reader role';
    END IF;
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO kyuubi_auth_reader', current_database());
    ALTER ROLE kyuubi_auth_reader SET default_transaction_read_only = on;
END;
$reader$;

REVOKE ALL ON SCHEMA kyuubi_auth FROM kyuubi_auth_reader;
GRANT USAGE ON SCHEMA kyuubi_auth, public TO kyuubi_auth_reader;
REVOKE ALL ON TABLE kyuubi_auth.kyuubi_service_accounts FROM kyuubi_auth_reader;
GRANT SELECT ON TABLE kyuubi_auth.kyuubi_service_accounts TO kyuubi_auth_reader;
GRANT EXECUTE ON FUNCTION public.crypt(text, text) TO kyuubi_auth_reader;

-- Do not repair PUBLIC grants by changing shared application permissions here.
DO $scope$
BEGIN
    IF has_database_privilege('kyuubi_auth_reader', current_database(), 'CREATE')
       OR EXISTS (
           SELECT 1 FROM pg_namespace n
           WHERE n.nspname NOT LIKE 'pg_%' AND n.nspname <> 'information_schema'
             AND has_schema_privilege('kyuubi_auth_reader', n.oid, 'CREATE')
       )
       OR EXISTS (
           SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
           WHERE n.nspname NOT LIKE 'pg_%' AND n.nspname <> 'information_schema'
             AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
             AND c.oid <> 'kyuubi_auth.kyuubi_service_accounts'::regclass
             AND has_table_privilege('kyuubi_auth_reader', c.oid,
                 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
       ) THEN
        RAISE EXCEPTION 'Auth reader has permissions outside its scope; review existing grants';
    END IF;
END;
$scope$;
