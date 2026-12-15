#!/usr/bin/env bash
# ==============================================================================
# Codex Release Automation Script
# ==============================================================================
# Automates the release process for Codex Android app:
# - Interactive version selection (major/minor/patch/custom bump)
# - Updates app/build.gradle.kts and README.md version badges
# - Runs unit tests (optional --skip-tests) and builds signed release APK
# - Verifies APK signature and generates SHA256 checksum
# - Creates git commit and annotated tag with changelog
# - Pushes to all configured remotes (github, gitlab) # codeberg disabled
# - Uploads APK + SHA256 to GitLab Generic Packages and creates GitLab Release
#   directly via GitLab REST API (if GITLAB_TOKEN & GITLAB_PROJECT_ID set)
#
# Usage:
#   ./release.sh                    # Interactive mode (default)
#   ./release.sh --query            # Show current version and exit
#   ./release.sh --version 2.20.0   # Release specific version
#   ./release.sh --dry-run          # Preview without making changes
#   ./release.sh --debug            # Show detailed build/test output
#   ./release.sh --major            # Auto-select major version bump
#   ./release.sh --minor            # Auto-select minor version bump
#   ./release.sh --patch            # Auto-select patch version bump
#   ./release.sh --clean            # Run ./gradlew clean before building
#   ./release.sh --skip-tests       # Skip ./gradlew testDebugUnitTest
#   ./release.sh --force            # Skip git status check
#
# Setup:
#   1. Copy .env.example to .env
#   2. Fill in your GitLab token (api scope) and project ID
#   3. Set file permissions: chmod 600 .env
#
# Environment Variables:
#   GITLAB_TOKEN=your_token         # Enable GitLab Packages + Release API
#   GITLAB_PROJECT_ID=12345678      # Your GitLab project ID
# ==============================================================================

set -euo pipefail  # Exit on error, undefined vars, pipe failures

# ==============================================================================
# CONFIGURATION
# ==============================================================================

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="${SCRIPT_DIR}"
BUILD_GRADLE="${PROJECT_ROOT}/app/build.gradle.kts"
README="${PROJECT_ROOT}/README.md"
ENV_FILE="${PROJECT_ROOT}/.env"
BACKUP_DIR="${PROJECT_ROOT}/.release_backup"
LOGS_DIR="${PROJECT_ROOT}/logs"
# REMOTES=("github" "gitlab" "codeberg")
REMOTES=("github" "gitlab")
MAX_KEPT_LOGS=10
MAX_KEPT_BACKUPS=5

# ANSI color codes
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
BOLD='\033[1m'
NC='\033[0m'  # No Color

# Global state variables
DRY_RUN=false
FORCE=false
QUERY_ONLY=false
DEBUG=false
RUN_CLEAN=false
SKIP_TESTS=false
AUTO_BUMP=""
SPECIFIED_VERSION=""
CURRENT_VERSION=""
CURRENT_VERSION_CODE=""
NEW_VERSION=""
NEW_VERSION_CODE=""
PREVIOUS_TAG=""
CHANGELOG=""
GITLAB_APK_URL=""
GITLAB_SHA_URL=""
GITLAB_RELEASE_URL=""
GITLAB_DIRECT_APK_URL=""
GITLAB_RELEASE_CREATED=false
ROLLBACK_NEEDED=false
STASH_CREATED=false
TAG_CREATED=false
COMMIT_CREATED=false
PUSH_STARTED=false
PUSHED_REMOTES=()
FAILED_REMOTES=()

# ==============================================================================
# UTILITY FUNCTIONS
# ==============================================================================

log_info() {
    echo -e "${BLUE}[i]${NC} $1"
}

log_success() {
    echo -e "${GREEN}[+]${NC} $1"
}

log_warning() {
    echo -e "${YELLOW}[!]${NC} $1"
}

log_error() {
    echo -e "${RED}[x]${NC} $1"
}

log_header() {
    echo ""
    echo -e "${BOLD}$1${NC}"
    echo "========================================"
}

prompt_yes_no() {
    local prompt="$1"
    local default="${2:-N}"
    local response=""

    if [[ "$default" == "Y" ]]; then
        read -r -p "$prompt [Y/n]: " response
        [[ -z "$response" || "$response" =~ ^[Yy]$ ]]
    else
        read -r -p "$prompt [y/N]: " response
        [[ "$response" =~ ^[Yy]$ ]]
    fi
}

parse_semver_parts() {
    local version="$1"
    local base_version="${version%%-*}"
    local major minor patch
    IFS='.' read -r major minor patch <<< "$base_version"
    echo "$((10#${major:-0})) $((10#${minor:-0})) $((10#${patch:-0}))"
}

is_valid_gitlab_config() {
    local token="${GITLAB_TOKEN:-}"
    local project_id="${GITLAB_PROJECT_ID:-}"
    [[ -n "$token" && "$token" != "your_gitlab_token_here" \
       && -n "$project_id" && "$project_id" != "your_project_id_here" && "$project_id" != "YOUR_PROJECT_ID" ]]
}

query_version() {
    if [[ ! -f "${BUILD_GRADLE}" ]]; then
        log_error "Not in Codex project root. Expected to find: app/build.gradle.kts"
        exit 1
    fi

    local version_code version_name latest_tag
    version_code=$(grep "^\s*versionCode = " "${BUILD_GRADLE}" | sed 's/.*= *//' | tr -d '[:space:]')
    version_name=$(grep "^\s*versionName = " "${BUILD_GRADLE}" | sed 's/.*"\(.*\)".*/\1/' | tr -d '\r')
    latest_tag=$(git -C "${PROJECT_ROOT}" describe --tags --abbrev=0 2>/dev/null || echo "none")

    log_header "Current Codex Version"
    echo "Version Name: ${version_name}"
    echo "Version Code: ${version_code}"
    echo "Latest Tag:   ${latest_tag}"
    echo ""

    local major minor patch next_code
    read -r major minor patch <<< "$(parse_semver_parts "$version_name")"
    next_code=$((10#${version_code} + 1))

    echo "Next versions would be:"
    echo "  Major: $((major + 1)).0.0 (code: ${next_code})"
    echo "  Minor: ${major}.$((minor + 1)).0 (code: ${next_code})"
    echo "  Patch: ${major}.${minor}.$((patch + 1)) (code: ${next_code})"
    echo ""

    exit 0
}

# ==============================================================================
# ERROR HANDLING AND ROLLBACK
# ==============================================================================

rollback() {
    local error_msg="$1"

    if [[ "$ROLLBACK_NEEDED" == "false" ]]; then
        return
    fi

    # Prevent re-entrant rollback
    ROLLBACK_NEEDED=false

    log_error "ERROR: $error_msg"

    if [[ "$PUSH_STARTED" == "true" ]]; then
        log_warning "Push to remotes had already started; skipping automatic local rollback."
        log_warning "Inspect git status/remotes and complete any remaining steps manually."
        exit 1
    fi

    log_warning "Rolling back local changes..."

    cd "${PROJECT_ROOT}"

    # 1. Delete tag if created locally (before resetting commit)
    if [[ "$TAG_CREATED" == "true" && -n "$NEW_VERSION" ]]; then
        if git tag -l | grep -q "^v${NEW_VERSION}$"; then
            git tag -d "v${NEW_VERSION}" 2>/dev/null || true
            log_info "- Deleted local tag v${NEW_VERSION}"
        fi
    fi

    # 2. Reset commit BEFORE restoring files so working tree stays clean
    if [[ "$COMMIT_CREATED" == "true" && -n "$NEW_VERSION" ]]; then
        local last_commit_msg
        last_commit_msg=$(git log -1 --format=%s 2>/dev/null || echo "")
        if [[ "$last_commit_msg" == "Release v${NEW_VERSION}" ]]; then
            git reset --soft HEAD~1 2>/dev/null || true
            log_info "- Reverted local commit"
        fi
    fi

    # 3. Unstage and restore modified files
    git reset HEAD "${BUILD_GRADLE}" "${README}" 2>/dev/null || true

    if [[ -f "${BACKUP_DIR}/build.gradle.kts.bak" ]]; then
        cp "${BACKUP_DIR}/build.gradle.kts.bak" "${BUILD_GRADLE}"
        log_info "- Restored build.gradle.kts"
    else
        git checkout -- "${BUILD_GRADLE}" 2>/dev/null || true
    fi

    if [[ -f "${BACKUP_DIR}/README.md.bak" ]]; then
        cp "${BACKUP_DIR}/README.md.bak" "${README}"
        log_info "- Restored README.md"
    else
        git checkout -- "${README}" 2>/dev/null || true
    fi

    # 4. Restore stashed changes if we auto-stashed them
    if [[ "$STASH_CREATED" == "true" ]]; then
        if git stash pop >/dev/null 2>&1; then
            log_info "- Restored auto-stashed changes"
        else
            log_warning "- Could not auto-pop stash; run 'git stash list' to recover"
        fi
    fi

    log_warning "Rollback complete. Safe to re-run script."
    exit 1
}

cleanup_on_exit() {
    :
}

trap 'rollback "Script failed at line $LINENO"' ERR
trap 'rollback "Interrupted by user"' INT TERM
trap cleanup_on_exit EXIT

# ==============================================================================
# PRE-FLIGHT CHECKS
# ==============================================================================

check_dependencies() {
    log_info "Checking required tools..."
    local missing=()
    for cmd in git curl sha256sum; do
        if ! command -v "$cmd" &>/dev/null; then
            missing+=("$cmd")
        fi
    done

    if [[ ${#missing[@]} -gt 0 ]]; then
        log_error "Missing required tools: ${missing[*]}"
        exit 1
    fi

    if ! command -v jq &>/dev/null && ! command -v python3 &>/dev/null; then
        log_warning "Neither jq nor python3 found; GitLab Release creation will be skipped"
    fi

    log_success "Required tools verified"
}

check_working_directory() {
    log_info "Checking working directory..."

    if [[ ! -f "${BUILD_GRADLE}" ]]; then
        log_error "Not in Codex project root. Expected to find: app/build.gradle.kts"
        exit 1
    fi

    cd "${PROJECT_ROOT}"
    log_success "Working directory verified"
}

check_git_status() {
    if [[ "$FORCE" == "true" ]]; then
        log_warning "Skipping git status check (--force flag)"
        return
    fi

    log_info "Checking git status..."

    local status
    status=$(git status --porcelain)

    if [[ -n "$status" ]]; then
        log_warning "Working directory has uncommitted changes:"
        echo "$status"
        echo ""

        if ! prompt_yes_no "Continue anyway? (Tracked and untracked changes will be stashed)"; then
            log_info "Aborted by user"
            exit 0
        fi

        log_info "Stashing changes..."
        git stash push -u -m "release.sh auto-stash $(date +%Y-%m-%d_%H:%M:%S)"
        STASH_CREATED=true
        log_success "Changes stashed"
    else
        log_success "Working directory is clean"
    fi
}

check_keystore() {
    log_info "Checking keystore configuration..."

    local props_file="${PROJECT_ROOT}/keystore.properties"
    if [[ ! -f "$props_file" ]]; then
        log_error "keystore.properties not found"
        log_error "Cannot sign release APK without keystore configuration"
        exit 1
    fi

    local keystore_file
    keystore_file=$(grep "^storeFile=" "$props_file" | head -n1 | cut -d'=' -f2- | tr -d '\r' | xargs)

    if [[ -z "$keystore_file" ]]; then
        log_error "storeFile= not found in keystore.properties"
        exit 1
    fi

    local resolved_keystore="$keystore_file"
    if [[ "$keystore_file" != /* ]]; then
        resolved_keystore="${PROJECT_ROOT}/${keystore_file}"
    fi

    if [[ ! -f "$resolved_keystore" ]]; then
        log_error "Keystore file not found: ${resolved_keystore}"
        log_error "Cannot sign release APK"
        exit 1
    fi

    log_success "Keystore configuration verified"
}

check_gradle() {
    log_info "Checking Gradle wrapper..."

    if [[ ! -x "${PROJECT_ROOT}/gradlew" ]]; then
        log_error "Gradle wrapper not found or not executable"
        exit 1
    fi

    log_success "Gradle wrapper verified"
}

check_environment() {
    log_info "Checking environment variables..."

    local gitlab_token="${GITLAB_TOKEN:-}"
    local gitlab_project_id="${GITLAB_PROJECT_ID:-}"

    if [[ -z "$gitlab_token" || "$gitlab_token" == "your_gitlab_token_here" ]]; then
        log_warning "GITLAB_TOKEN not set"
        log_info "GitLab APK upload and Release creation will be skipped unless you set it"
        echo ""
        read -r -s -p "Enter GitLab token (leave empty to skip): " gitlab_token
        echo ""
        if [[ -n "$gitlab_token" ]]; then
            export GITLAB_TOKEN="$gitlab_token"
            log_success "GITLAB_TOKEN set for this session"
        fi
    fi

    if [[ -n "${GITLAB_TOKEN:-}" && ( -z "$gitlab_project_id" || "$gitlab_project_id" == "your_project_id_here" || "$gitlab_project_id" == "YOUR_PROJECT_ID" ) ]]; then
        log_warning "GITLAB_PROJECT_ID not set"
        echo ""
        read -r -p "Enter GitLab project ID: " gitlab_project_id
        if [[ -n "$gitlab_project_id" ]]; then
            export GITLAB_PROJECT_ID="$gitlab_project_id"
            log_success "GITLAB_PROJECT_ID set for this session"
        fi
    fi

    if is_valid_gitlab_config; then
        log_success "GitLab API credentials configured (project ID: ${GITLAB_PROJECT_ID})"
    else
        log_warning "GitLab upload/release will be skipped (missing token or project ID)"
    fi
}

check_branch() {
    log_info "Checking git branch..."

    local current_branch
    current_branch=$(git rev-parse --abbrev-ref HEAD)

    if [[ "$current_branch" != "master" ]]; then
        log_error "Must be on master branch to run release script"
        log_error "Current branch: $current_branch"
        log_error "Please switch to master branch with: git checkout master"
        exit 1
    fi

    log_success "On master branch"
}

check_remotes() {
    log_info "Checking git remotes..."

    local all_ok=true

    for remote in "${REMOTES[@]}"; do
        if ! git remote get-url "${remote}" &>/dev/null; then
            log_warning "Remote '${remote}' not configured"
            all_ok=false
            continue
        fi

        local remote_head
        if remote_head=$(git ls-remote "${remote}" refs/heads/master 2>/dev/null | awk '{print $1}'); then
            if [[ -n "$remote_head" ]] && ! git merge-base --is-ancestor "$remote_head" HEAD 2>/dev/null; then
                log_warning "Local master may be behind '${remote}/master' (${remote_head:0:8})"
                if ! prompt_yes_no "Continue anyway without pulling from ${remote}?"; then
                    log_info "Aborted by user"
                    exit 0
                fi
            fi
        else
            log_warning "Could not reach remote '${remote}' during pre-flight check"
            all_ok=false
        fi
    done

    if [[ "$all_ok" == "true" ]]; then
        log_success "All remotes configured and reachable"
    else
        log_warning "Some remotes are missing or unreachable"
    fi
}

check_tag_exists() {
    local tag="v${NEW_VERSION}"

    # Check local tags
    if git tag -l | grep -q "^${tag}$"; then
        log_error "Tag ${tag} already exists locally"

        if prompt_yes_no "Delete existing local tag and continue?"; then
            git tag -d "${tag}"
            log_success "Deleted local tag ${tag}"
        else
            log_info "Aborted by user"
            exit 0
        fi
    fi

    # Check remote tags (explicitly distinguish network error from tag existence)
    for remote in "${REMOTES[@]}"; do
        if git remote get-url "${remote}" &>/dev/null; then
            local remote_tags=""
            if ! remote_tags=$(git ls-remote --tags "${remote}" "refs/tags/${tag}" 2>/dev/null); then
                log_warning "Could not check tag ${tag} on '${remote}' (remote unreachable)"
                continue
            fi
            if [[ -n "$remote_tags" ]]; then
                log_error "Tag ${tag} already exists on remote '${remote}'"
                log_error "Delete the remote tag manually before proceeding"
                exit 1
            fi
        fi
    done
}

# ==============================================================================
# VERSION MANAGEMENT
# ==============================================================================

parse_current_version() {
    log_info "Parsing current version..."

    CURRENT_VERSION_CODE=$(grep "^\s*versionCode = " "${BUILD_GRADLE}" | sed 's/.*= *//' | tr -d '[:space:]')
    CURRENT_VERSION=$(grep "^\s*versionName = " "${BUILD_GRADLE}" | sed 's/.*"\(.*\)".*/\1/' | tr -d '\r')

    if [[ -z "$CURRENT_VERSION" || -z "$CURRENT_VERSION_CODE" ]]; then
        log_error "Failed to parse current version from ${BUILD_GRADLE}"
        exit 1
    fi

    log_success "Current version: ${CURRENT_VERSION} (code: ${CURRENT_VERSION_CODE})"
}

calculate_new_version() {
    local bump_type="$1"

    local major minor patch
    read -r major minor patch <<< "$(parse_semver_parts "$CURRENT_VERSION")"

    case "$bump_type" in
        major)
            NEW_VERSION="$((major + 1)).0.0"
            ;;
        minor)
            NEW_VERSION="${major}.$((minor + 1)).0"
            ;;
        patch)
            NEW_VERSION="${major}.${minor}.$((patch + 1))"
            ;;
        specified)
            NEW_VERSION="$SPECIFIED_VERSION"
            if ! [[ "$NEW_VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
                log_error "Invalid version format. Expected: MAJOR.MINOR.PATCH (e.g., 2.20.0)"
                log_error "Provided: $NEW_VERSION"
                exit 1
            fi
            ;;
        custom)
            read -r -p "Enter new version (current: ${CURRENT_VERSION}): " NEW_VERSION
            if ! [[ "$NEW_VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
                log_error "Invalid version format. Expected: MAJOR.MINOR.PATCH (e.g., 2.20.0)"
                exit 1
            fi
            ;;
        *)
            log_error "Invalid bump type: $bump_type"
            exit 1
            ;;
    esac

    NEW_VERSION_CODE=$((10#${CURRENT_VERSION_CODE} + 1))
}

prompt_version_selection() {
    if [[ -n "$SPECIFIED_VERSION" ]]; then
        calculate_new_version "specified"
        log_success "Selected version: ${NEW_VERSION} (code: ${NEW_VERSION_CODE})"
        return
    fi

    if [[ -n "$AUTO_BUMP" ]]; then
        calculate_new_version "$AUTO_BUMP"
        log_success "Selected version: ${NEW_VERSION} (code: ${NEW_VERSION_CODE})"
        return
    fi

    log_header "Version Selection"

    local major minor patch
    read -r major minor patch <<< "$(parse_semver_parts "$CURRENT_VERSION")"

    echo "Current version: ${CURRENT_VERSION} (versionCode: ${CURRENT_VERSION_CODE})"
    echo ""
    echo "Select version bump type:"
    echo "[1] Major (${CURRENT_VERSION} -> $((major + 1)).0.0)"
    echo "[2] Minor (${CURRENT_VERSION} -> ${major}.$((minor + 1)).0)"
    echo "[3] Patch (${CURRENT_VERSION} -> ${major}.${minor}.$((patch + 1)))"
    echo "[4] Custom (enter manually)"
    echo "[q] Quit"
    echo ""

    local choice
    read -r -p "Choice: " choice

    case "$choice" in
        1) calculate_new_version "major" ;;
        2) calculate_new_version "minor" ;;
        3) calculate_new_version "patch" ;;
        4) calculate_new_version "custom" ;;
        q|Q) log_info "Aborted by user"; exit 0 ;;
        *) log_error "Invalid choice"; exit 1 ;;
    esac

    log_success "Selected version: ${NEW_VERSION} (code: ${NEW_VERSION_CODE})"
}

confirm_version() {
    log_header "Release Summary"

    echo "Current: v${CURRENT_VERSION} (code: ${CURRENT_VERSION_CODE})"
    echo "New:     v${NEW_VERSION} (code: ${NEW_VERSION_CODE})"
    echo ""
    echo "This will:"
    echo "  - Update app/build.gradle.kts"
    echo "  - Update README.md badges"
    if [[ "$SKIP_TESTS" == "false" ]]; then
        echo "  - Run unit tests (./gradlew testDebugUnitTest)"
    fi
    if [[ "$RUN_CLEAN" == "true" ]]; then
        echo "  - Run ./gradlew clean"
    fi
    echo "  - Build & verify signed release APK"
    echo "  - Create git commit & annotated tag v${NEW_VERSION}"
    echo "  - Push to: $(printf '%s' "${REMOTES[*]}" | sed 's/ /, /g')"
    if is_valid_gitlab_config; then
        echo "  - Upload APK + SHA256 to GitLab Generic Packages"
        echo "  - Create GitLab Release v${NEW_VERSION} with direct APK asset links"
    fi
    echo ""

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN MODE - No changes will be made"
        return
    fi

    if ! prompt_yes_no "Proceed with release?" "Y"; then
        log_info "Aborted by user"
        exit 0
    fi
}

# ==============================================================================
# CHANGELOG GENERATION
# ==============================================================================

get_previous_tag() {
    log_info "Finding previous tag..."

    PREVIOUS_TAG=$(git describe --tags --abbrev=0 2>/dev/null || echo "")

    if [[ -z "$PREVIOUS_TAG" ]]; then
        log_warning "No previous tags found, using initial commit"
        PREVIOUS_TAG=$(git rev-list --max-parents=0 HEAD)
    else
        log_success "Previous tag: ${PREVIOUS_TAG}"
    fi
}

generate_changelog() {
    log_info "Generating changelog..."

    CHANGELOG=$(git log "${PREVIOUS_TAG}..HEAD" --oneline --no-merges --pretty=format:"- %s (%h)" || echo "")

    if [[ -z "$CHANGELOG" ]]; then
        log_warning "No commits found since ${PREVIOUS_TAG}"
        CHANGELOG="- No changes"
    fi

    if [[ "$DRY_RUN" == "false" ]]; then
        mkdir -p "${BACKUP_DIR}"
        echo "$CHANGELOG" > "${BACKUP_DIR}/CHANGELOG_v${NEW_VERSION}.txt"
    fi

    log_success "Changelog generated"
}

preview_changelog() {
    log_header "Changelog Preview"

    echo "Changes since ${PREVIOUS_TAG}:"
    echo ""
    echo "$CHANGELOG"
    echo ""

    if [[ "$DRY_RUN" == "true" ]]; then
        return
    fi

    if ! prompt_yes_no "Changelog looks good?" "Y"; then
        log_info "Aborted by user"
        exit 0
    fi

    # Enable rollback once user approves and we begin modifying files
    ROLLBACK_NEEDED=true
}

# ==============================================================================
# FILE MODIFICATIONS
# ==============================================================================

create_backups() {
    if [[ "$DRY_RUN" == "true" ]]; then
        return
    fi

    log_info "Creating backups..."

    mkdir -p "${BACKUP_DIR}"
    cp "${BUILD_GRADLE}" "${BACKUP_DIR}/build.gradle.kts.bak"
    cp "${README}" "${BACKUP_DIR}/README.md.bak"

    log_success "Backups created in ${BACKUP_DIR}"
}

update_build_gradle() {
    log_info "Updating build.gradle.kts..."

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would update versionCode to ${NEW_VERSION_CODE}, versionName to ${NEW_VERSION}"
        return
    fi

    awk -v code="${NEW_VERSION_CODE}" -v name="${NEW_VERSION}" '
    /^[[:space:]]*versionCode = / {
        sub(/versionCode = .*/, "versionCode = " code)
    }
    /^[[:space:]]*versionName = / {
        sub(/versionName = .*/, "versionName = \"" name "\"")
    }
    {print}
    ' "${BUILD_GRADLE}" > "${BUILD_GRADLE}.tmp" && mv "${BUILD_GRADLE}.tmp" "${BUILD_GRADLE}"

    log_success "build.gradle.kts updated"
}

update_readme() {
    log_info "Updating README.md badges..."

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would update shields.io version badges to v${NEW_VERSION}"
        return
    fi

    # Anchored strictly to shields.io badge URLs (skipping HTML-commented lines) so hyphens in GitLab URLs (/-/releases) are never touched
    sed -E -i "/^<!--/!s|(img\.shields\.io/badge/[^-]+-)v[0-9]+\.[0-9]+\.[0-9]+(-)|\1v${NEW_VERSION}\2|g" "${README}"

    log_success "README.md updated"
}

verify_file_changes() {
    log_header "File Changes"

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Skipping git diff preview"
        return
    fi

    echo "Changes to be committed:"
    echo ""

    echo "build.gradle.kts:"
    if git diff --quiet "${BUILD_GRADLE}"; then
        echo "  (no changes)"
    else
        git diff "${BUILD_GRADLE}" | sed 's/^/  /'
    fi
    echo ""

    echo "README.md:"
    if git diff --quiet "${README}"; then
        echo "  (no changes)"
    else
        git diff "${README}" | sed 's/^/  /'
    fi
    echo ""

    if ! prompt_yes_no "Confirm changes?" "Y"; then
        rollback "Changes rejected by user"
    fi
}

# ==============================================================================
# BUILD & TEST PROCESS
# ==============================================================================

run_gradle_task() {
    local task="$1"
    local label="$2"
    local log_prefix="$3"

    mkdir -p "${LOGS_DIR}"
    cd "${PROJECT_ROOT}"

    if [[ "$DEBUG" == "true" ]]; then
        if ! ./gradlew "$task"; then
            rollback "Gradle ${task} failed"
        fi
    else
        local log_file="${LOGS_DIR}/${log_prefix}_$(date +%Y%m%d_%H%M%S).log"
        echo -n "${label}... "

        ./gradlew "$task" > "$log_file" 2>&1 &
        local task_pid=$!

        while kill -0 "$task_pid" 2>/dev/null; do
            echo -n "."
            sleep 2
        done

        if ! wait "$task_pid"; then
            echo " FAILED"
            echo ""
            echo "Last 25 lines of ${log_file}:"
            tail -25 "$log_file"
            rollback "Gradle ${task} failed"
        fi

        echo " DONE"
    fi
}

run_unit_tests() {
    if [[ "$SKIP_TESTS" == "true" ]]; then
        log_warning "Skipping unit tests (--skip-tests flag)"
        return
    fi

    log_info "Running unit tests..."

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would run ./gradlew testDebugUnitTest"
        return
    fi

    run_gradle_task "testDebugUnitTest" "Testing" "test"
    log_success "Unit tests passed"
}

clean_build() {
    if [[ "$RUN_CLEAN" == "false" ]]; then
        return
    fi

    log_info "Cleaning build directory..."

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would run ./gradlew clean"
        return
    fi

    run_gradle_task "clean" "Cleaning" "clean"
    log_success "Build cleaned"
}

build_apk() {
    log_info "Building release APK (this may take a few minutes)..."

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would run ./gradlew assembleRelease"
        return
    fi

    run_gradle_task "assembleRelease" "Building" "build"
    log_success "APK build completed"
}

find_apksigner() {
    if command -v apksigner &>/dev/null; then
        command -v apksigner
        return
    fi

    local sdk_dir="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    if [[ -z "$sdk_dir" && -f "${PROJECT_ROOT}/local.properties" ]]; then
        sdk_dir=$(grep "^sdk\.dir=" "${PROJECT_ROOT}/local.properties" | head -n1 | cut -d'=' -f2- | tr -d '\r')
    fi

    if [[ -n "$sdk_dir" && -d "${sdk_dir}/build-tools" ]]; then
        local candidate
        candidate=$(find "${sdk_dir}/build-tools" -maxdepth 2 -name apksigner -type f 2>/dev/null | sort -V | tail -n1)
        if [[ -n "$candidate" && -x "$candidate" ]]; then
            echo "$candidate"
            return
        fi
    fi
}

verify_apk() {
    local apk_path="${PROJECT_ROOT}/app/build/outputs/apk/release/codex-v${NEW_VERSION}.apk"

    log_info "Verifying APK..."

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would verify APK and signature at ${apk_path}"
        return
    fi

    if [[ ! -f "$apk_path" ]]; then
        rollback "APK not found at expected location: ${apk_path}"
    fi

    local apk_size
    apk_size=$(du -h "$apk_path" | cut -f1)
    log_success "APK found: codex-v${NEW_VERSION}.apk (${apk_size})"

    local apksigner_bin
    apksigner_bin=$(find_apksigner || true)
    if [[ -n "$apksigner_bin" ]]; then
        if "$apksigner_bin" verify --print-certs "$apk_path" >/dev/null 2>&1; then
            log_success "APK signature verified (apksigner)"
        else
            rollback "APK signature verification failed (apksigner)"
        fi
    elif command -v jarsigner &>/dev/null; then
        if jarsigner -verify "$apk_path" >/dev/null 2>&1; then
            log_success "APK signature verified (jarsigner)"
        else
            log_warning "jarsigner verification returned non-zero (v2/v3-only APK signatures require apksigner)"
        fi
    else
        log_warning "Neither apksigner nor jarsigner found; skipped signature verification"
    fi
}

generate_checksum() {
    log_info "Generating SHA256 checksum..."

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would generate SHA256 checksum"
        return
    fi

    cd "${PROJECT_ROOT}/app/build/outputs/apk/release"

    local apk_file="codex-v${NEW_VERSION}.apk"
    local checksum_file="${apk_file}.sha256"

    sha256sum "$apk_file" > "$checksum_file"

    local checksum
    checksum=$(cut -d' ' -f1 "$checksum_file")

    log_success "SHA256: ${checksum:0:16}..."

    cd "${PROJECT_ROOT}"
}

# ==============================================================================
# GIT OPERATIONS
# ==============================================================================

create_commit() {
    log_info "Creating git commit..."

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would commit changes"
        return
    fi

    git add "${BUILD_GRADLE}" "${README}"

    git commit -m "Release v${NEW_VERSION}

- Bump versionCode to ${NEW_VERSION_CODE}
- Bump versionName to ${NEW_VERSION}
- Update README version badges"

    COMMIT_CREATED=true

    log_success "Commit created"
}

create_tag() {
    log_info "Creating annotated tag..."

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would create tag v${NEW_VERSION}"
        return
    fi

    local checksum=""
    local checksum_file="${PROJECT_ROOT}/app/build/outputs/apk/release/codex-v${NEW_VERSION}.apk.sha256"
    if [[ -f "$checksum_file" ]]; then
        checksum=$(cut -d' ' -f1 "$checksum_file")
    fi

    local tag_message="Release v${NEW_VERSION}

Changelog:
${CHANGELOG}

Signed APK: codex-v${NEW_VERSION}.apk"

    if [[ -n "$checksum" ]]; then
        tag_message="${tag_message}
SHA256: ${checksum}"
    fi

    git tag -a "v${NEW_VERSION}" -m "$tag_message"

    TAG_CREATED=true

    log_success "Tag v${NEW_VERSION} created"
}

push_to_remotes() {
    log_header "Pushing to Remotes"

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would push master and v${NEW_VERSION} to remotes"
        return
    fi

    PUSH_STARTED=true

    for remote in "${REMOTES[@]}"; do
        if ! git remote get-url "${remote}" &>/dev/null; then
            log_warning "Skipping ${remote} (not configured)"
            continue
        fi

        log_info "Pushing to ${remote}..."

        if git push --atomic "${remote}" master "v${NEW_VERSION}" 2>/dev/null; then
            log_success "${remote} updated"
            PUSHED_REMOTES+=("${remote}")
        else
            if git push "${remote}" master && git push "${remote}" "v${NEW_VERSION}"; then
                log_success "${remote} updated"
                PUSHED_REMOTES+=("${remote}")
            else
                log_error "Failed to push to ${remote}"
                FAILED_REMOTES+=("${remote}")
            fi
        fi
    done

    if [[ ${#FAILED_REMOTES[@]} -gt 0 ]]; then
        log_warning "Some remotes failed. You can manually retry with:"
        for remote in "${FAILED_REMOTES[@]}"; do
            echo "  git push ${remote} master && git push ${remote} v${NEW_VERSION}"
        done
    fi
}

verify_remotes() {
    if [[ "$DRY_RUN" == "true" ]]; then
        return
    fi

    log_info "Verifying tag on pushed remotes..."

    for remote in "${PUSHED_REMOTES[@]}"; do
        if git ls-remote --tags "${remote}" "refs/tags/v${NEW_VERSION}" 2>/dev/null | grep -q "refs/tags/v${NEW_VERSION}$"; then
            log_success "${remote} has tag v${NEW_VERSION}"
        else
            log_warning "Could not confirm tag v${NEW_VERSION} on ${remote}"
        fi
    done
}

# ==============================================================================
# GITLAB PACKAGES & RELEASE API
# ==============================================================================

upload_to_gitlab_packages() {
    log_header "GitLab Package Upload & Release"

    if [[ "$DRY_RUN" == "true" ]]; then
        log_warning "DRY RUN: Would upload APK + SHA256 to GitLab Packages and create GitLab Release"
        return
    fi

    if ! is_valid_gitlab_config; then
        log_info "GitLab credentials not configured, skipping GitLab package upload and release"
        return
    fi

    local apk_dir="${PROJECT_ROOT}/app/build/outputs/apk/release"
    local apk_file="codex-v${NEW_VERSION}.apk"
    local sha_file="${apk_file}.sha256"
    local apk_path="${apk_dir}/${apk_file}"
    local sha_path="${apk_dir}/${sha_file}"
    local base_url="https://gitlab.com/api/v4/projects/${GITLAB_PROJECT_ID}/packages/generic/codex/${NEW_VERSION}"
    local apk_package_url="${base_url}/${apk_file}"
    local sha_package_url="${base_url}/${sha_file}"

    log_info "Uploading ${apk_file} to GitLab Generic Packages..."
    if curl --fail --silent --show-error \
           --header "PRIVATE-TOKEN: ${GITLAB_TOKEN}" \
           --upload-file "$apk_path" \
           "$apk_package_url" >/dev/null; then
        log_success "APK uploaded to GitLab Packages"
        GITLAB_APK_URL="$apk_package_url"
    else
        log_error "Failed to upload APK to GitLab Packages"
        log_info "Skipping GitLab Release creation; you can upload manually later"
        return
    fi

    if [[ -f "$sha_path" ]]; then
        log_info "Uploading ${sha_file} to GitLab Generic Packages..."
        if curl --fail --silent --show-error \
               --header "PRIVATE-TOKEN: ${GITLAB_TOKEN}" \
               --upload-file "$sha_path" \
               "$sha_package_url" >/dev/null; then
            log_success "SHA256 checksum uploaded to GitLab Packages"
            GITLAB_SHA_URL="$sha_package_url"
        else
            log_warning "Failed to upload SHA256 checksum to GitLab Packages (continuing)"
        fi
    fi

    create_gitlab_release
}

build_gitlab_release_payload() {
    local tag_name="$1"
    local title="$2"
    local description="$3"
    local apk_name="$4"
    local apk_url="$5"
    local sha_name="$6"
    local sha_url="$7"

    if command -v jq &>/dev/null; then
        jq -n \
            --arg name "$title" \
            --arg tag_name "$tag_name" \
            --arg description "$description" \
            --arg apk_name "$apk_name" \
            --arg apk_url "$apk_url" \
            --arg apk_path "/${apk_name}" \
            --arg sha_name "$sha_name" \
            --arg sha_url "$sha_url" \
            --arg sha_path "/${sha_name}" \
            '{
                name: $name,
                tag_name: $tag_name,
                description: $description,
                assets: {
                    links: (
                        [{
                            name: $apk_name,
                            url: $apk_url,
                            direct_asset_path: $apk_path,
                            link_type: "package"
                        }]
                        + (if $sha_url != "" then [{
                            name: $sha_name,
                            url: $sha_url,
                            direct_asset_path: $sha_path,
                            link_type: "other"
                        }] else [] end)
                    )
                }
            }'
    elif command -v python3 &>/dev/null; then
        python3 - "$tag_name" "$title" "$description" "$apk_name" "$apk_url" "$sha_name" "$sha_url" <<'PYEOF'
import json, sys
tag_name, title, description, apk_name, apk_url, sha_name, sha_url = sys.argv[1:]
links = [{
    "name": apk_name,
    "url": apk_url,
    "direct_asset_path": f"/{apk_name}",
    "link_type": "package",
}]
if sha_url:
    links.append({
        "name": sha_name,
        "url": sha_url,
        "direct_asset_path": f"/{sha_name}",
        "link_type": "other",
    })
print(json.dumps({
    "name": title,
    "tag_name": tag_name,
    "description": description,
    "assets": {"links": links},
}))
PYEOF
    else
        return 1
    fi
}

create_gitlab_release() {
    # Ensure gitlab push succeeded so the tag exists on GitLab
    local gitlab_pushed=false
    for remote in "${PUSHED_REMOTES[@]}"; do
        if [[ "$remote" == "gitlab" ]]; then
            gitlab_pushed=true
            break
        fi
    done

    if [[ "$gitlab_pushed" == "false" ]]; then
        log_warning "GitLab remote was not pushed; skipping GitLab Release creation"
        return
    fi

    local apk_file="codex-v${NEW_VERSION}.apk"
    local sha_file="${apk_file}.sha256"
    local sha_path="${PROJECT_ROOT}/app/build/outputs/apk/release/${sha_file}"
    local checksum=""
    if [[ -f "$sha_path" ]]; then
        checksum=$(cut -d' ' -f1 "$sha_path")
    fi

    local release_description
    release_description=$(cat <<EOF
## Changelog
${CHANGELOG}

## Download
- **APK:** \`${apk_file}\`
- **SHA256:** \`${checksum}\`
- **Compare:** ${PREVIOUS_TAG}...v${NEW_VERSION}
EOF
)

    local payload
    if ! payload=$(build_gitlab_release_payload \
        "v${NEW_VERSION}" \
        "Release v${NEW_VERSION}" \
        "$release_description" \
        "$apk_file" \
        "$GITLAB_APK_URL" \
        "$sha_file" \
        "$GITLAB_SHA_URL"); then
        log_warning "Could not build JSON payload (install jq or python3); skipping GitLab Release creation"
        return
    fi

    log_info "Creating GitLab Release v${NEW_VERSION}..."

    local response_file
    response_file=$(mktemp)
    local http_code
    http_code=$(curl --silent --show-error \
        --output "$response_file" \
        --write-out "%{http_code}" \
        --request POST \
        --header "PRIVATE-TOKEN: ${GITLAB_TOKEN}" \
        --header "Content-Type: application/json" \
        --data "$payload" \
        "https://gitlab.com/api/v4/projects/${GITLAB_PROJECT_ID}/releases" || echo "000")

    if [[ "$http_code" == "201" || "$http_code" == "200" ]]; then
        GITLAB_RELEASE_CREATED=true
        GITLAB_RELEASE_URL="https://gitlab.com/BlindMint/codex/-/releases/v${NEW_VERSION}"
        GITLAB_DIRECT_APK_URL="${GITLAB_RELEASE_URL}/downloads/${apk_file}"
        log_success "GitLab Release created: ${GITLAB_RELEASE_URL}"
    elif [[ "$http_code" == "409" ]]; then
        log_warning "GitLab Release v${NEW_VERSION} already exists (HTTP 409)"
        GITLAB_RELEASE_URL="https://gitlab.com/BlindMint/codex/-/releases/v${NEW_VERSION}"
    else
        log_error "Failed to create GitLab Release (HTTP ${http_code})"
        cat "$response_file"
        echo ""
    fi

    rm -f "$response_file"
}

prune_old_artifacts() {
    if [[ "$DRY_RUN" == "true" ]]; then
        return
    fi

    if [[ -d "${LOGS_DIR}" ]]; then
        local old_logs
        old_logs=$(find "${LOGS_DIR}" -maxdepth 1 -type f -name "*.log" -printf "%T@ %p\n" 2>/dev/null \
            | sort -rn | tail -n +$((MAX_KEPT_LOGS + 1)) | cut -d' ' -f2-)
        if [[ -n "$old_logs" ]]; then
            echo "$old_logs" | xargs -r rm -f
        fi
    fi

    if [[ -d "${BACKUP_DIR}" ]]; then
        local old_changelogs
        old_changelogs=$(find "${BACKUP_DIR}" -maxdepth 1 -type f -name "CHANGELOG_*.txt" -printf "%T@ %p\n" 2>/dev/null \
            | sort -rn | tail -n +$((MAX_KEPT_BACKUPS + 1)) | cut -d' ' -f2-)
        if [[ -n "$old_changelogs" ]]; then
            echo "$old_changelogs" | xargs -r rm -f
        fi
    fi
}

# ==============================================================================
# COMPLETION SUMMARY
# ==============================================================================

show_completion_summary() {
    log_header "Release v${NEW_VERSION} Completed!"

    if [[ "$DRY_RUN" == "true" ]]; then
        echo "DRY RUN completed - no changes were made"
        echo ""
        echo "To perform the actual release, run without --dry-run flag"
        return
    fi

    local apk_path="${PROJECT_ROOT}/app/build/outputs/apk/release/codex-v${NEW_VERSION}.apk"
    local sha_path="${apk_path}.sha256"

    local commit_hash checksum=""
    commit_hash=$(git log -1 --format=%h)

    if [[ -f "$sha_path" ]]; then
        checksum=$(cut -d' ' -f1 "$sha_path")
    fi

    echo ""
    echo "Changelog:"
    echo ""
    echo "$CHANGELOG"
    echo ""

    echo "Git Status:"
    echo "  Commit: ${commit_hash} \"Release v${NEW_VERSION}\""
    echo "  Tag:    v${NEW_VERSION}"
    if [[ ${#PUSHED_REMOTES[@]} -gt 0 ]]; then
        echo "  Pushed: $(printf '%s' "${PUSHED_REMOTES[*]}" | sed 's/ /, /g')"
    else
        echo "  Pushed: (none)"
    fi
    if [[ ${#FAILED_REMOTES[@]} -gt 0 ]]; then
        echo "  Failed: $(printf '%s' "${FAILED_REMOTES[*]}" | sed 's/ /, /g')"
    fi
    echo ""

    echo "Release Links:"
    echo ""
    echo "GitLab:"
    if [[ "$GITLAB_RELEASE_CREATED" == "true" ]]; then
        echo "  Release:      ${GITLAB_RELEASE_URL}"
        echo "  Direct APK:   ${GITLAB_DIRECT_APK_URL}"
        echo "  Package URL:  ${GITLAB_APK_URL}"
    else
        echo "  Create:       https://gitlab.com/BlindMint/codex/-/releases/new?tag_name=v${NEW_VERSION}"
        if [[ -n "${GITLAB_APK_URL:-}" ]]; then
            echo "  Package URL:  ${GITLAB_APK_URL}"
        fi
    fi
    echo ""
    echo "GitHub:"
    echo "  https://github.com/BlindMint/codex/releases/new?tag=v${NEW_VERSION}"
    echo ""
    # echo "Codeberg:"
    # echo "  https://codeberg.org/BlindMint/codex/releases/new?tag=v${NEW_VERSION}"
    # echo ""

    local apk_download_url="${GITLAB_DIRECT_APK_URL:-${GITLAB_APK_URL:-}}"
    # echo "Copy/Paste Release Content (GitHub / Codeberg):"
    echo "Copy/Paste Release Content (GitHub):"
    echo ""
    echo "# Release v${NEW_VERSION}"
    echo ""
    echo "## Changelog"
    echo "${CHANGELOG}"
    echo ""
    if [[ -n "$apk_download_url" ]]; then
        echo "## Downloads"
        echo ""
        echo "**APK:** [codex-v${NEW_VERSION}.apk](${apk_download_url})"
        if [[ -n "$checksum" ]]; then
            echo "**SHA256:** \`$checksum\`"
        fi
        echo ""
    fi

    echo "Build Artifacts:"
    echo "  APK:    ${apk_path}"
    echo "  SHA256: ${sha_path}"
    echo ""
    echo "Open APK directory:"
    echo "  xdg-open \"$(dirname "${apk_path}")\""
    echo ""

    if [[ "$STASH_CREATED" == "true" ]]; then
        log_warning "Reminder: uncommitted changes were stashed before release. Run 'git stash pop' to restore them."
    fi

    log_success "Backups preserved in: ${BACKUP_DIR}"
}

# ==============================================================================
# MAIN EXECUTION
# ==============================================================================

parse_args() {
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --query|-q)
                QUERY_ONLY=true
                shift
                ;;
            --version|-v)
                if [[ $# -lt 2 ]] || [[ "${2:-}" == --* ]]; then
                    log_error "--version requires a version number (e.g., --version 2.20.0)"
                    exit 1
                fi
                SPECIFIED_VERSION="$2"
                shift 2
                ;;
            --dry-run)
                DRY_RUN=true
                log_warning "DRY RUN MODE ENABLED"
                shift
                ;;
            --force)
                FORCE=true
                shift
                ;;
            --clean)
                RUN_CLEAN=true
                shift
                ;;
            --skip-tests)
                SKIP_TESTS=true
                shift
                ;;
            --major)
                AUTO_BUMP="major"
                shift
                ;;
            --minor)
                AUTO_BUMP="minor"
                shift
                ;;
            --patch)
                AUTO_BUMP="patch"
                shift
                ;;
            --debug|--verbose)
                DEBUG=true
                log_info "DEBUG MODE ENABLED - Detailed output will be shown"
                shift
                ;;
            -h|--help)
                echo "Codex Release Automation Script"
                echo ""
                echo "Usage: $0 [OPTIONS]"
                echo ""
                echo "Options:"
                echo "  -q, --query          Show current version and exit"
                echo "  -v, --version X.Y.Z  Release specific version (e.g., --version 2.20.0)"
                echo "  --dry-run            Preview changes without making them"
                echo "  --force              Skip git status check"
                echo "  --clean              Run ./gradlew clean before building"
                echo "  --skip-tests         Skip ./gradlew testDebugUnitTest"
                echo "  --debug              Show detailed build/test output"
                echo "  --major              Auto-select major version bump"
                echo "  --minor              Auto-select minor version bump"
                echo "  --patch              Auto-select patch version bump"
                echo "  -h, --help           Show this help message"
                echo ""
                echo "Examples:"
                echo "  $0                   # Interactive mode"
                echo "  $0 --query           # Show current version"
                echo "  $0 --version 2.20.0  # Release version 2.20.0"
                echo "  $0 --patch           # Auto-bump patch version"
                echo "  $0 --dry-run --minor # Preview minor version bump"
                echo ""
                echo "Environment Variables:"
                echo "  GITLAB_TOKEN=your_token         # Enable GitLab Packages + Release API"
                echo "  GITLAB_PROJECT_ID=12345678      # Your GitLab project ID"
                echo ""
                echo "Or create a .env file in the project root (see .env.example)"
                echo ""
                exit 0
                ;;
            *)
                log_error "Unknown option: $1"
                echo "Use --help for usage information"
                exit 1
                ;;
        esac
    done
}

main() {
    # Load environment variables from project root .env file if it exists
    if [[ -f "${ENV_FILE}" ]]; then
        set -a
        # shellcheck disable=SC1090
        source "${ENV_FILE}"
        set +a
        log_info ".env file loaded"
    fi

    parse_args "$@"

    # Handle query mode early
    if [[ "$QUERY_ONLY" == "true" ]]; then
        query_version
    fi

    log_header "Codex Release Automation"

    # Phase 1: Pre-flight checks
    check_dependencies
    check_working_directory
    check_branch
    check_git_status
    check_keystore
    check_gradle
    check_environment
    check_remotes

    # Phase 2: Version selection
    parse_current_version
    prompt_version_selection
    check_tag_exists
    confirm_version

    # Phase 3: Changelog
    get_previous_tag
    generate_changelog
    preview_changelog

    # Phase 4: File modifications
    create_backups
    update_build_gradle
    update_readme
    verify_file_changes

    # Phase 5: Test & Build
    clean_build
    run_unit_tests
    build_apk
    verify_apk
    generate_checksum

    # Phase 6: Git operations
    create_commit
    create_tag
    push_to_remotes
    verify_remotes

    # Phase 7: GitLab Packages & Release API (runs after tag exists on GitLab)
    upload_to_gitlab_packages

    # Phase 8: Housekeeping & Completion
    prune_old_artifacts
    show_completion_summary

    # Disable rollback (success)
    ROLLBACK_NEEDED=false

    if [[ ${#FAILED_REMOTES[@]} -gt 0 ]]; then
        exit 1
    fi
}

main "$@"
