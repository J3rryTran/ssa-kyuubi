#!/usr/bin/env python3
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Explicit PostgreSQL operator tool; never called during Gateway startup."""

import argparse
from contextlib import contextmanager
from dataclasses import dataclass, field
import json
import os
from pathlib import Path
import re
import secrets
import stat
import sys

ROOT = Path(__file__).resolve().parent
DEFAULT_DATABASE = "kyuubi_standalone_test"
USER_PATTERN = re.compile(r"[A-Za-z0-9_.@-]{1,128}", re.ASCII)
HASH_PATTERN = re.compile(r"\$2a\$1[0-5]\$[./A-Za-z0-9]{53}", re.ASCII)
LOCK_SQL = "SELECT pg_advisory_xact_lock(hashtext('kyuubi.jdbc.auth'), 1)"
ACCOUNT_SQL = """
SELECT service_user, secret_hash, enabled, secret_version, created_at, secret_rotated_at
FROM kyuubi_auth.kyuubi_service_accounts WHERE service_user = %s
"""


class ProvisionError(Exception):
    """Safe operator-facing message without credentials or SQL parameters."""


@dataclass
class Account:
    user: str
    secret_hash: str = field(repr=False)
    enabled: bool
    version: int
    created_at: object
    rotated_at: object

    def public(self):
        return {
            "service_user": self.user,
            "enabled": self.enabled,
            "secret_version": self.version,
            "created_at": str(self.created_at),
            "secret_rotated_at": str(self.rotated_at),
        }


def validate_user(user):
    if not USER_PATTERN.fullmatch(user):
        raise ProvisionError("Invalid service-account name.")


def validate_cost(cost):
    if not 10 <= cost <= 15:
        raise ProvisionError("bcrypt cost must be between 10 and 15.")


def validate_secret(secret):
    if not 32 <= len(secret) <= 72 or any(not 33 <= ord(c) <= 126 for c in secret):
        raise ProvisionError("Secret must contain 32-72 printable non-whitespace ASCII bytes.")
    return secret


@contextmanager
def secret_directory(path):
    path = Path(os.path.abspath(os.path.expanduser(str(path))))
    directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        info = os.fstat(directory)
        if info.st_uid != os.geteuid() or info.st_mode & 0o022:
            raise ProvisionError("Secret directory must be owned by this operator and not writable by others.")
        yield directory, path.name
    finally:
        os.close(directory)


def read_secret(path):
    with secret_directory(path) as (directory, name):
        descriptor = os.open(
            name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory
        )
        with os.fdopen(descriptor, "rb") as stream:
            info = os.fstat(stream.fileno())
            if (
                not stat.S_ISREG(info.st_mode)
                or info.st_uid != os.geteuid()
                or info.st_mode & 0o077
                or info.st_nlink != 1
            ):
                raise ProvisionError("Secret file must be private, regular, owned by this operator and not linked.")
            value = stream.read(129).decode("ascii").removesuffix("\n").removesuffix("\r")
    return validate_secret(value)


def new_secret(path):
    value = secrets.token_urlsafe(32)
    with secret_directory(path) as (directory, name):
        descriptor = os.open(
            name, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
            0o600, dir_fd=directory
        )
        with os.fdopen(descriptor, "w", encoding="ascii") as stream:
            os.fchmod(stream.fileno(), 0o600)
            stream.write(value + "\n")
            stream.flush()
            os.fsync(stream.fileno())
        os.fsync(directory)
    return value


def existing_or_new_secret(path):
    try:
        return read_secret(path)
    except FileNotFoundError:
        return new_secret(path)


def auth_query():
    return " ".join(
        line.strip() for line in (ROOT / "authentication-query.sql").read_text().splitlines()
        if line.strip() and not line.lstrip().startswith("--")
    )


def prepared_auth_query(user, password):
    values = {"user": user, "password": password}
    query = auth_query()
    parameters = tuple(values[key] for key in re.findall(r"\$\{([^}]+)}", query))
    return re.sub(r"\$\{[^}]+}", "%s", query), parameters


def authenticate(connection, user, password):
    query, parameters = prepared_auth_query(user, password)
    return connection.execute(query, parameters).fetchone() is not None


def account(connection, user, lock=False):
    row = connection.execute(ACCOUNT_SQL + (" FOR UPDATE" if lock else ""), (user,)).fetchone()
    return Account(*row) if row else None


def require_account(connection, user):
    current = account(connection, user, lock=True)
    if current is None:
        raise ProvisionError("Service account does not exist.")
    return current


def secret_matches(connection, current, secret):
    if not HASH_PATTERN.fullmatch(current.secret_hash):
        return False
    return connection.execute(
        "SELECT public.crypt(%s, %s) = %s",
        (secret, current.secret_hash, current.secret_hash),
    ).fetchone()[0] is True


def initialize(connection):
    with connection.transaction():
        connection.execute(LOCK_SQL)
        connection.execute((ROOT / "schema.sql").read_text())
        connection.execute((ROOT / "reader-role.sql").read_text())
    return "INITIALIZED", {}


def provision(connection, user, secret_file, cost=12):
    validate_user(user)
    validate_cost(cost)
    with connection.transaction():
        connection.execute(LOCK_SQL)
        current = account(connection, user, lock=True)
        if current:
            try:
                secret = read_secret(secret_file)
            except FileNotFoundError:
                raise ProvisionError("Account exists; restore its secret file. Nothing was rotated.") from None
            if not secret_matches(connection, current, secret):
                raise ProvisionError("Existing account does not match this secret file.")
            return "EXISTS_UNCHANGED", current.public()
        secret = existing_or_new_secret(secret_file)
        connection.execute(
            """INSERT INTO kyuubi_auth.kyuubi_service_accounts
               (service_user, secret_hash, description)
               VALUES (%s, public.crypt(%s, public.gen_salt('bf', %s)), %s)""",
            (user, secret, cost, "Internal Gateway credential for trusted Notebook backend"),
        )
        return "CREATED", account(connection, user).public()


def disable(connection, user):
    with connection.transaction():
        connection.execute(LOCK_SQL)
        require_account(connection, user)
        connection.execute(
            "UPDATE kyuubi_auth.kyuubi_service_accounts SET enabled = FALSE WHERE service_user = %s",
            (user,),
        )
        return "DISABLED", account(connection, user).public()


def enable(connection, user, secret_file):
    with connection.transaction():
        connection.execute(LOCK_SQL)
        current = require_account(connection, user)
        if not secret_matches(connection, current, read_secret(secret_file)):
            raise ProvisionError("Current secret file is required to enable this account.")
        connection.execute(
            "UPDATE kyuubi_auth.kyuubi_service_accounts SET enabled = TRUE WHERE service_user = %s",
            (user,),
        )
        return "ENABLED", account(connection, user).public()


def rotate(connection, user, secret_file, expected_version, cost=12):
    validate_cost(cost)
    if expected_version < 1:
        raise ProvisionError("Expected version must be positive.")
    with connection.transaction():
        connection.execute(LOCK_SQL)
        current = require_account(connection, user)
        if current.version != expected_version:
            if (
                current.version == expected_version + 1
                and secret_matches(connection, current, read_secret(secret_file))
            ):
                return "ROTATION_ALREADY_APPLIED", current.public()
            raise ProvisionError("Secret version conflict; inspect status before retrying.")
        secret = existing_or_new_secret(secret_file)
        if secret_matches(connection, current, secret):
            raise ProvisionError("Rotation requires a different secret file/value.")
        connection.execute(
            """UPDATE kyuubi_auth.kyuubi_service_accounts
               SET secret_hash = public.crypt(%s, public.gen_salt('bf', %s)),
                   secret_version = secret_version + 1, secret_rotated_at = CURRENT_TIMESTAMP
               WHERE service_user = %s AND secret_version = %s""",
            (secret, cost, user, expected_version),
        )
        return "ROTATED", account(connection, user).public()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", help="Authorize an explicit DB mutation")
    parser.add_argument("--expected-database", default=DEFAULT_DATABASE)
    parser.add_argument("--service-user", default="kyuubi-sa")
    commands = parser.add_subparsers(dest="command", required=True)
    for command in ("query", "init", "status", "disable", "provision", "rotate", "enable", "verify"):
        subparser = commands.add_parser(command)
        if command in ("provision", "rotate", "enable", "verify"):
            subparser.add_argument("--secret-file", type=Path, required=True)
        if command in ("provision", "rotate"):
            subparser.add_argument("--cost", type=int, default=12)
        if command == "rotate":
            subparser.add_argument("--expected-version", type=int, required=True)
    args = parser.parse_args(argv)
    try:
        validate_user(args.service_user)
        if args.command == "query":
            print(auth_query())
            return 0
        if args.command in ("init", "disable", "provision", "rotate", "enable") and not args.apply:
            raise ProvisionError("Mutation requires --apply before the subcommand; nothing was changed.")
        try:
            import psycopg
        except ImportError:
            raise ProvisionError("Install deploy/jdbc-auth/requirements.txt in an operator virtualenv.") from None
        with psycopg.connect(
            "", autocommit=True, connect_timeout=5,
            application_name="kyuubi-jdbc-auth-operator"
        ) as connection:
            if connection.info.dbname != args.expected_database:
                raise ProvisionError("Database differs from --expected-database; nothing was changed.")
            connection.execute("SET statement_timeout = '30s'")
            connection.execute("SET lock_timeout = '5s'")
            if args.command == "verify":
                accepted = authenticate(connection, args.service_user, read_secret(args.secret_file))
                print(json.dumps({"result": "ACCEPTED" if accepted else "REJECTED"}))
                return 0 if accepted else 1
            if args.command == "status":
                current = account(connection, args.service_user)
                result, metadata = "FOUND" if current else "NOT_FOUND", current.public() if current else {}
            elif args.command == "init":
                result, metadata = initialize(connection)
            elif args.command == "disable":
                result, metadata = disable(connection, args.service_user)
            elif args.command == "enable":
                result, metadata = enable(connection, args.service_user, args.secret_file)
            elif args.command == "provision":
                result, metadata = provision(connection, args.service_user, args.secret_file, args.cost)
            else:
                result, metadata = rotate(
                    connection, args.service_user, args.secret_file, args.expected_version, args.cost
                )
            print(json.dumps({"result": result, **metadata}))
        return 0
    except ProvisionError as error:
        print(str(error), file=sys.stderr)
    except Exception:
        # DB errors can contain a DSN, bound secret or hash. Never echo the original exception.
        print(
            "Operation failed or its commit outcome is unknown. No success was confirmed. "
            "Keep generated secret files for a safe retry.",
            file=sys.stderr,
        )
    return 2


if __name__ == "__main__":
    sys.exit(main())
