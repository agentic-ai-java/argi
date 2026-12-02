#!/usr/bin/env bash
#
# Copyright 2026 the original author or authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

# Cross-repository compatibility gate (issue #229): install the candidate Core into
# an isolated Maven repository, install the Extensions repository against it with the
# candidate version bound explicitly, then resolve the Extensions dependency graph and
# require every Core artifact in it to carry the candidate version. Mixed Core
# versions and a silent fallback to the Extensions default both fail the gate.
#
# Rebuilt for #229 after the legacy gate was removed in b51312054 ("remove legacy
# gates"): the legacy version never passed -Dargi.version, so Extensions kept
# resolving its own default (e.g. 2.1.0-RC1) while the candidate was RC2-SNAPSHOT.
#
# Usage:
#   verify-extensions-compatibility.sh /path/to/argi-extensions [--core-dir /path/to/argi]
#   verify-extensions-compatibility.sh --self-test
#
# Environment:
#   MAVEN_CMD                Maven binary used for Extensions when its own mvnw is missing
#   EXTENSIONS_COMPAT_MAVEN_REPO  caller-owned repository path (kept isolated, not deleted)

set -euo pipefail

GROUP_ID="io.github.agentic-ai-java"
EXTENSIONS_DEFAULT_VERSION_NOTE="the Extensions repository default (argi.version)"

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
core_dir_default="$(cd "${script_dir}/../.." && pwd)"

usage() {
	echo "Usage: $0 [--self-test] /path/to/argi-extensions [--core-dir /path/to/argi]" >&2
	echo "   or: $0 --self-test" >&2
}

# --- pure helpers, covered by --self-test ---------------------------------------------

# Parse the effective project version out of a `mvn help:evaluate -DforceStdout`
# output: the last non-empty line that looks like a version.
candidate_version_from_output() {
	local output="$1"
	local version
	version="$(printf '%s\n' "${output}" | sed '/^[[:space:]]*$/d' | tail -n 1 | tr -d '\r')"
	if [[ -z "${version}" || "${version}" == "null" || "${version}" == *'$'*
			|| ! "${version}" =~ ^[0-9][0-9A-Za-z._-]*$ ]]; then
		return 1
	fi
	printf '%s' "${version}"
}

# Verify that every resolved Core artifact carries the candidate version:
# Extensions also depends on Core, and its own reactor modules share the same
# groupId while carrying the Extensions revision, so the artifactIds installed by
# the candidate Core build (`core_artifacts_file`) are what distinguishes Core
# artifacts from Extensions' own modules. A single matching artifact is not
# enough: every Core artifact that resolves at any other version rejects the
# gate, so a mixed Core version set can never pass. Prints the matched
# coordinates so the run log proves the candidate artifacts were used.
verify_candidate_coordinates() {
	local list_file="$1"
	local candidate_version="$2"
	local core_artifacts_file="$3"
	if [[ ! -f "${list_file}" ]]; then
		echo "VERIFY-FAIL: dependency list file is missing: ${list_file}" >&2
		return 1
	fi
	if [[ ! -s "${core_artifacts_file}" ]]; then
		echo "VERIFY-FAIL: candidate Core artifact list is missing or empty: ${core_artifacts_file}" >&2
		return 1
	fi
	local matched=0
	local mismatched=0
	local line artifact version
	local -a fields
	while IFS= read -r line; do
		line="${line%$'\r'}"
		line="${line#"${line%%[![:space:]]*}"}"
		[[ "${line}" == "${GROUP_ID}:"* ]] || continue
		IFS=':' read -r -a fields <<< "${line}"
		[[ "${#fields[@]}" -ge 4 ]] || continue
		artifact="${fields[1]}"
		grep -qxF -e "${artifact}" "${core_artifacts_file}" || continue
		# dependency:list writes g:a:type[:classifier]:version (optionally followed
		# by a scope), so the version is anchored from the right.
		version="${fields[$((${#fields[@]} - 1))]}"
		case "${version}" in
			compile | runtime | test | provided | system)
				version="${fields[$((${#fields[@]} - 2))]}"
				;;
		esac
		if [[ "${version}" == "${candidate_version}" ]]; then
			matched=$((matched + 1))
			printf 'COORDINATE: %s\n' "${line}"
		else
			echo "VERIFY-FAIL: Core artifact ${artifact} resolved at version ${version} instead of the candidate ${candidate_version}; mixed Core versions are not allowed" >&2
			mismatched=$((mismatched + 1))
		fi
	done < "${list_file}"
	if [[ "${mismatched}" -gt 0 ]]; then
		return 1
	fi
	if [[ "${matched}" -eq 0 ]]; then
		echo "VERIFY-FAIL: no ${GROUP_ID}:argi-*:${candidate_version} Core artifact was resolved; the build silently fell back to ${EXTENSIONS_DEFAULT_VERSION_NOTE}" >&2
		return 1
	fi
	echo "COORDINATES-OK: ${matched} Core artifact coordinates resolved at ${GROUP_ID}:argi-*:${candidate_version}"
	return 0
}

# --- candidate version extraction ------------------------------------------------------

extract_candidate_version() {
	local core_dir="$1"
	local output
	if [[ -x "${core_dir}/mvnw" ]]; then
		output="$(cd "${core_dir}" && ./mvnw -B -q help:evaluate -Dexpression=project.version -DforceStdout 2>/dev/null || true)"
	else
		output="$(cd "${core_dir}" && ${MAVEN_CMD:-mvn} -B -q help:evaluate -Dexpression=project.version -DforceStdout 2>/dev/null || true)"
	fi
	candidate_version_from_output "${output}"
}

# --- self-test (issue #229 acceptance: script tests, no Maven needed) ------------------

self_test() {
	local failures=0
	local tmp
	tmp="$(mktemp -d "${TMPDIR:-/tmp}/argi-compat-selftest.XXXXXX")"
	trap 'rm -rf "${tmp}"' EXIT

	# 1. Two repositories with different versions: the candidate version wins over the
	#    Extensions default. A fake help:evaluate output parses to the candidate.
	local parsed
	if parsed="$(candidate_version_from_output $'Some warnings\n2.1.0-RC2-SNAPSHOT\n')" \
		&& [[ "${parsed}" == "2.1.0-RC2-SNAPSHOT" ]]; then
		echo "SELF-TEST 1 OK: candidate version extracted from mixed output (2.1.0-RC2-SNAPSHOT)"
	else
		echo "SELF-TEST 1 FAIL: expected 2.1.0-RC2-SNAPSHOT, got: ${parsed:-<empty>}" >&2
		failures=$((failures + 1))
	fi

	# 2. A placeholder or blank output is rejected instead of being bound literally.
	if parsed="$(candidate_version_from_output '${revision}')" ; then
		echo "SELF-TEST 2 FAIL: placeholder output must be rejected, got: ${parsed}" >&2
		failures=$((failures + 1))
	elif parsed="$(candidate_version_from_output '')"; then
		echo "SELF-TEST 2 FAIL: empty output must be rejected" >&2
		failures=$((failures + 1))
	else
		echo "SELF-TEST 2 OK: placeholder and empty outputs are rejected"
	fi

	# 3. Default version resolvable: a dependency list carrying the candidate version
	#    passes the coordinate verification and prints the evidence.
	printf '%s\n' \
		"${GROUP_ID}:argi-agent-api:jar:2.1.0-RC2-SNAPSHOT:compile" \
		"${GROUP_ID}:argi-bom:jar:2.1.0-RC2-SNAPSHOT:compile" \
		> "${tmp}/list-ok"
	printf '%s\n' argi-agent-api argi-bom > "${tmp}/core-artifacts-ok"
	if verify_candidate_coordinates "${tmp}/list-ok" "2.1.0-RC2-SNAPSHOT" "${tmp}/core-artifacts-ok" > "${tmp}/verify-ok.out" 2>&1; then
		if grep -q "COORDINATES-OK: 2 Core artifact coordinates" "${tmp}/verify-ok.out" \
			&& grep -q "COORDINATE: ${GROUP_ID}:argi-agent-api:jar:2.1.0-RC2-SNAPSHOT" "${tmp}/verify-ok.out"; then
			echo "SELF-TEST 3 OK: candidate coordinates verified and printed as evidence"
		else
			echo "SELF-TEST 3 FAIL: verification passed without printing the evidence" >&2
			failures=$((failures + 1))
		fi
	else
		echo "SELF-TEST 3 FAIL: a resolvable candidate must pass the coordinate check" >&2
		failures=$((failures + 1))
	fi

	# 4. No Core artifact at all: a list that only carries non-Core artifacts proves
	#    the build silently fell back to the Extensions default and must fail.
	printf '%s\n' "${GROUP_ID}:argi-document-model:jar:3.0.0:compile" > "${tmp}/list-default"
	if verify_candidate_coordinates "${tmp}/list-default" "2.1.0-RC2-SNAPSHOT" "${tmp}/core-artifacts-ok" \
		> "${tmp}/verify-fallback.out" 2>&1; then
		echo "SELF-TEST 4 FAIL: a non-candidate dependency list must fail the gate" >&2
		failures=$((failures + 1))
	elif grep -q "silently fell back" "${tmp}/verify-fallback.out"; then
		echo "SELF-TEST 4 OK: silent fallback to the Extensions default is rejected"
	else
		echo "SELF-TEST 4 FAIL: rejection must explain the silent fallback" >&2
		failures=$((failures + 1))
	fi

	# 5. One candidate artifact must not let a mixed Core version set pass. The second
	#    line uses the classifier form written by dependency:list (no scope suffix).
	printf '%s\n' \
		"${GROUP_ID}:argi-agent-api:jar:2.1.0-RC2-SNAPSHOT:compile" \
		"${GROUP_ID}:argi-graph-core:jar:tests:2.1.0-RC1" \
		> "${tmp}/list-mixed"
	printf '%s\n' argi-agent-api argi-graph-core > "${tmp}/core-artifacts-mixed"
	if verify_candidate_coordinates "${tmp}/list-mixed" "2.1.0-RC2-SNAPSHOT" "${tmp}/core-artifacts-mixed" \
		> "${tmp}/verify-mixed.out" 2>&1; then
		echo "SELF-TEST 5 FAIL: one matching artifact must not hide a mixed Core version set" >&2
		failures=$((failures + 1))
	elif grep -q "Core artifact argi-graph-core resolved at version 2.1.0-RC1" "${tmp}/verify-mixed.out"; then
		echo "SELF-TEST 5 OK: every Core artifact must carry the candidate version"
	else
		echo "SELF-TEST 5 FAIL: rejection must name the offending Core artifact and version" >&2
		failures=$((failures + 1))
	fi

	# 6. Extensions' own reactor modules share the groupId but keep the Extensions
	#    revision: they are not Core artifacts and must not fail the gate.
	printf '%s\n' \
		"${GROUP_ID}:argi-document-model:jar:3.0.0:compile" \
		"${GROUP_ID}:argi-agent-api:jar:2.1.0-RC2-SNAPSHOT:compile" \
		> "${tmp}/list-extensions-own"
	if verify_candidate_coordinates "${tmp}/list-extensions-own" "2.1.0-RC2-SNAPSHOT" "${tmp}/core-artifacts-ok" \
		> "${tmp}/verify-extensions-own.out" 2>&1 \
		&& grep -q "COORDINATES-OK: 1 Core artifact coordinates" "${tmp}/verify-extensions-own.out"; then
		echo "SELF-TEST 6 OK: Extensions' own artifacts at another version are ignored"
	else
		echo "SELF-TEST 6 FAIL: Extensions' own artifacts must not be mistaken for Core" >&2
		failures=$((failures + 1))
	fi

	if [[ "${failures}" -ne 0 ]]; then
		echo "SELF-TEST FAILED: ${failures} scenario(s)" >&2
		return 1
	fi
	trap - EXIT
	rm -rf "${tmp}"
	echo "SELF-TEST PASSED: 6 scenarios"
	return 0
}

# --- main gate --------------------------------------------------------------------------

main() {
	local extensions_dir=""
	local core_dir="${core_dir_default}"
	# Cleanup runs from the EXIT trap after main has returned: these must be global.
	declare -g maven_repo owned_maven_repo tmp_parent
	while [[ $# -gt 0 ]]; do
		case "$1" in
			--core-dir)
				core_dir="$(cd "$2" && pwd)"
				shift 2
				;;
			*)
				if [[ -z "${extensions_dir}" ]]; then
					extensions_dir="$1"
				else
					usage
					exit 2
				fi
				shift
				;;
		esac
	done
	if [[ -z "${extensions_dir}" || ! -d "${extensions_dir}" || ! -f "${extensions_dir}/pom.xml" ]]; then
		usage
		exit 2
	fi
	extensions_dir="$(cd "${extensions_dir}" && pwd)"
	if [[ ! -f "${core_dir}/pom.xml" ]]; then
		echo "Core directory must contain a pom.xml: ${core_dir}" >&2
		exit 2
	fi

	# These are the trap-shared globals declared above; do not redeclare them local
	# here — a local would shadow them and cleanup would read unset values after main
	# returned, leaking the temporary repository.
	tmp_parent="${TMPDIR:-/tmp}"
	if [[ -n "${EXTENSIONS_COMPAT_MAVEN_REPO:-}" ]]; then
		maven_repo="$(cd "${EXTENSIONS_COMPAT_MAVEN_REPO}" && pwd)"
		owned_maven_repo="0"
	else
		maven_repo="$(mktemp -d "${tmp_parent%/}/argi-extensions-compat-m2.XXXXXX")"
		owned_maven_repo="1"
	fi
	readonly maven_repo

	local inside=false
	[[ "${maven_repo}/" == "${core_dir}"/* || "${core_dir}/" == "${maven_repo}"/* ]] && inside=true
	[[ "${maven_repo}/" == "${extensions_dir}"/* || "${extensions_dir}/" == "${maven_repo}"/* ]] && inside=true
	if [[ "${inside}" == "true" ]]; then
		echo "The Maven repository must not live inside a Core or Extensions source tree: ${maven_repo}" >&2
		exit 2
	fi

	cleanup() {
		if [[ "${owned_maven_repo}" == "1" && "${maven_repo}" == "${tmp_parent%/}"/argi-extensions-compat-m2.* && -d "${maven_repo}" ]]; then
			rm -rf "${maven_repo}"
		fi
	}
	trap cleanup EXIT

	echo "Extracting the candidate Core version from ${core_dir}"
	local candidate_version
	if ! candidate_version="$(extract_candidate_version "${core_dir}")"; then
		echo "VERIFY-FAIL: could not extract the candidate Core version from ${core_dir}; check that the build resolves its own revision" >&2
		exit 3
	fi
	echo "Candidate Core version: ${candidate_version} (Extensions default is deliberately overridden)"

	echo "Testing and installing Core ${candidate_version} into ${maven_repo}"
	(
		cd "${core_dir}"
		./mvnw -B -Dmaven.repo.local="${maven_repo}" clean install
	)

	# Snapshot the artifactIds installed by the candidate Core build before the
	# Extensions build adds its own modules under the same groupId: this is the
	# definition of "Core artifact" used by the coordinate verification.
	local core_artifacts_file="${maven_repo}/candidate-core-artifacts.txt"
	local core_group_path="${maven_repo}/io/github/agentic-ai-java"
	if [[ ! -d "${core_group_path}" ]]; then
		echo "VERIFY-FAIL: candidate Core installed no artifacts under ${GROUP_ID}" >&2
		exit 3
	fi
	find "${core_group_path}" -mindepth 1 -maxdepth 1 -type d | sed 's#.*/##' | sort > "${core_artifacts_file}"

	local extensions_maven="${extensions_dir}/mvnw"
	if [[ ! -x "${extensions_maven}" ]]; then
		extensions_maven="${MAVEN_CMD:-mvn}"
	fi

	echo "Installing Extensions from ${extensions_dir} against candidate Core ${candidate_version}"
	(
		cd "${extensions_dir}"
		# The dependency:list run below resolves sibling reactor modules from the
		# isolated repository, so they must be installed first. Tests run only after
		# the coordinate proof below.
		"${extensions_maven}" -B -f pom.xml -Dmaven.repo.local="${maven_repo}" \
			-Dargi.version="${candidate_version}" -DskipTests=true clean install
	)

	local list_file="${maven_repo}/candidate-dependency-list.txt"
	echo "Resolving the Extensions dependency graph bound to ${GROUP_ID}:argi-*:${candidate_version}"
	(
		cd "${extensions_dir}"
		# appendOutput=true is mandatory in a multi-module reactor: the default writes
		# (truncates) the same file once per module, so only the last module's list
		# would survive — for argi-extensions-bom that is just "none".
		"${extensions_maven}" -B -f pom.xml -Dmaven.repo.local="${maven_repo}" -Dargi.version="${candidate_version}" \
			dependency:list -DoutputFile="${list_file}" -DappendOutput=true -DincludeScope=test
	)
	if ! verify_candidate_coordinates "${list_file}" "${candidate_version}" "${core_artifacts_file}"; then
		exit 3
	fi

	echo "Testing Extensions from ${extensions_dir} against candidate Core ${candidate_version}"
	(
		cd "${extensions_dir}"
		"${extensions_maven}" -B -f pom.xml -Dmaven.repo.local="${maven_repo}" \
			-Dargi.version="${candidate_version}" test
	)
	echo "Compatibility gate passed: Extensions ran against candidate Core ${candidate_version}"
}

if [[ "${1:-}" == "--self-test" ]]; then
	self_test
	exit $?
fi

if [[ "${1:-}" == "--help" || "${1:-}" == "-h" ]]; then
	usage
	exit 0
fi

main "$@"
