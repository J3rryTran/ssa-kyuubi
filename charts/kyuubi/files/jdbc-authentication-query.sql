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

-- The query command strips comments for kyuubi.authentication.jdbc.query.
SELECT 1
FROM kyuubi_auth.kyuubi_service_accounts
WHERE service_user = ${user}
  AND enabled = TRUE
  AND CASE
      WHEN octet_length(CAST(${password} AS text)) BETWEEN 32 AND 72
       AND secret_hash ~ '^[$]2a[$]1[0-5][$][./A-Za-z0-9]{53}$'
      THEN secret_hash = public.crypt(${password}, secret_hash)
      ELSE FALSE
  END
