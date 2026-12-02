#!/usr/bin/env bash
# Claude Code PreToolUse hook: gate APK-producing Gradle builds.
#
# A build is allowed only when:
#   1. the working tree has no uncommitted changes, and
#   2. HEAD carries the tag v<versionName> read from app/build.gradle.kts.
#
# Exit 2 blocks the tool call and shows stderr to Claude/user.
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

payload="$(cat)"
command="$(printf '%s' "$payload" | jq -r '.tool_input.command // empty' 2>/dev/null)"
[ -z "$command" ] && exit 0

# Only Gradle invocations can produce an APK.
printf '%s' "$command" | grep -Eq '(^|[[:space:]/])gradlew?([[:space:]]|$)' || exit 0
# Dry runs and help/version probes do not produce an APK.
printf '%s' "$command" | grep -Eq -- '(^|[[:space:]])(--dry-run|--help|--version|-h|-v|-\\?)([[:space:]]|$)' && exit 0
# APK-producing tasks: assemble*, bundle*, package*, install*, build.
printf '%s' "$command" | grep -Eq '(^|[[:space:]:])(assemble[A-Za-z]*|bundle[A-Za-z]*|package[A-Za-z]*|install[A-Za-z]*|build)([[:space:]]|$)' || exit 0

version="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$ROOT/app/build.gradle.kts" | head -n 1)"
if [ -z "$version" ]; then
  echo "已阻止 APK 构建：无法从 app/build.gradle.kts 读取 versionName。" >&2
  exit 2
fi
tag="v$version"

dirty="$(git -C "$ROOT" status --porcelain 2>/dev/null || true)"
if [ -n "$dirty" ]; then
  cat >&2 <<EOF
已阻止 APK 构建：工作区有未提交改动。

规则：构建 APK 前必须先 git commit，并在 HEAD 上打版本 tag $tag。

请先执行：
  git add -A
  git commit -m "chore(release): $tag"
  git tag -a "$tag" -m "$tag"

若本次是同一版本上的新改动，请先提升 app/build.gradle.kts 的 versionCode/versionName，再用新版本号提交和打 tag。

未提交文件（最多 10 个）：
$(printf '%s\n' "$dirty" | head -n 10)
EOF
  exit 2
fi

head_commit="$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || true)"
tag_commit="$(git -C "$ROOT" rev-parse -q --verify "refs/tags/$tag^{commit}" 2>/dev/null || true)"
if [ -z "$tag_commit" ] || [ "$tag_commit" != "$head_commit" ]; then
  if [ -z "$tag_commit" ]; then
    reason="版本 tag $tag 不存在"
  else
    reason="版本 tag $tag 未指向 HEAD（HEAD 在 $tag 之后有新的提交）"
  fi
  cat >&2 <<EOF
已阻止 APK 构建：$reason。

规则：构建 APK 前必须提交当前版本并打 tag $tag，且 tag 必须指向 HEAD。

请先执行：
  git add -A
  git commit -m "chore(release): $tag"
  git tag -a "$tag" -m "$tag"

若 $version 已经构建发布过，请先提升 app/build.gradle.kts 的 versionCode/versionName，再为新版本提交和打 tag。
EOF
  exit 2
fi

exit 0
