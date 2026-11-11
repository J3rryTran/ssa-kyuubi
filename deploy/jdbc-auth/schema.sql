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

-- Administrative provisioning only; the CLI wraps both SQL files in one transaction.
DO $bootstrap$
DECLARE
    extension_schema text;
BEGIN
    SELECT n.nspname INTO extension_schema
      FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace
      WHERE e.extname = 'pgcrypto';
    IF extension_schema IS NULL THEN
        CREATE EXTENSION pgcrypto WITH SCHEMA public;
    ELSIF extension_schema <> 'public' THEN
        RAISE EXCEPTION 'pgcrypto is not in public; review its namespace before provisioning';
    END IF;
    IF to_regnamespace('kyuubi_auth') IS NOT NULL AND
       obj_description(to_regnamespace('kyuubi_auth'), 'pg_namespace')
           IS DISTINCT FROM 'kyuubi-jdbc-auth-v1' THEN
        RAISE EXCEPTION 'Refusing to adopt an unmanaged kyuubi_auth schema';
    END IF;
    IF to_regclass('kyuubi_auth.kyuubi_service_accounts') IS NOT NULL AND
       obj_description(to_regclass('kyuubi_auth.kyuubi_service_accounts'), 'pg_class')
           IS DISTINCT FROM 'kyuubi-jdbc-auth-v1' THEN
        RAISE EXCEPTION 'Refusing to adopt an unmanaged service-account table';
    END IF;
END;
$bootstrap$;

CREATE SCHEMA IF NOT EXISTS kyuubi_auth;
COMMENT ON SCHEMA kyuubi_auth IS 'kyuubi-jdbc-auth-v1';
REVOKE ALL ON SCHEMA kyuubi_auth FROM PUBLIC;
CREATE TABLE IF NOT EXISTS kyuubi_auth.kyuubi_service_accounts (
    service_user varchar(128) PRIMARY KEY,
    secret_hash text NOT NULL,
    description text NOT NULL DEFAULT '',
    enabled boolean NOT NULL DEFAULT true,
    secret_version bigint NOT NULL DEFAULT 1 CHECK (secret_version > 0),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    secret_rotated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT service_user_shape CHECK (service_user ~ '^[A-Za-z0-9_.@-]{1,128}$'),
    CONSTRAINT secret_hash_bcrypt CHECK (secret_hash ~ '^[$]2a[$]1[0-5][$][./A-Za-z0-9]{53}$')
);
COMMENT ON TABLE kyuubi_auth.kyuubi_service_accounts IS 'kyuubi-jdbc-auth-v1';
REVOKE ALL ON TABLE kyuubi_auth.kyuubi_service_accounts FROM PUBLIC;
