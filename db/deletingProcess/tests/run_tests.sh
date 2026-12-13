#!/usr/bin/env bash
# =============================================================================
# Runs the deletion-process test in a NEW, throwaway database and drops it afterwards.
# Never touches the BCAS database.
#
#   PGHOST=localhost PGPORT=5432 PGUSER=postgres ./tests/run_tests.sh
#   KEEP_DB=true ./tests/run_tests.sh      keep the test database to look around
# =============================================================================
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TEST_DB="${TEST_DB:-bcas_retention_test}"
export PGDATABASE=postgres

psql -X -q -v ON_ERROR_STOP=1 -c "DROP DATABASE IF EXISTS ${TEST_DB}" -c "CREATE DATABASE ${TEST_DB}"
cleanup() { [[ "${KEEP_DB:-false}" == "true" ]] || psql -X -q -d postgres -c "DROP DATABASE IF EXISTS ${TEST_DB}"; }
trap cleanup EXIT

export PGDATABASE="$TEST_DB"
psql -X -q -v ON_ERROR_STOP=1 -v app_schema=bcas_test -f "$DIR/hibernate_like_schema.sql"
psql -X -q -v ON_ERROR_STOP=1 -f "$DIR/../01_install_retention_objects.sql"
psql -X -q -v ON_ERROR_STOP=1 -f "$DIR/../01_install_retention_objects.sql"   # second install must be harmless
# Query results go to /dev/null; progress (\echo) and the "ok:" lines (stderr) stay visible.
psql -X -q -v ON_ERROR_STOP=1 -o /dev/null -f "$DIR/test_retention.sql"
