---
name: GitHub Repo Explorer
description: Look up a public GitHub repository (owner/repo) through the GitHub API and summarize what it actually is.
---

# GitHub Repo Explorer

Use this skill when the user asks about a specific public GitHub repository
named as `owner/repo` (for example "what is torvalds/linux?" or "summarize
facebook/react").

How to work:
1. Extract exactly one `owner` and `repo` from the user's request. If either
   part is missing or ambiguous, ask which repository they mean instead of guessing.
2. Call the bundled `github_repo_lookup` tool once with that owner and repo.
3. Summarize only facts present in the tool output: full name, description,
   primary language, stars, forks, open issues, default branch and license.
   Never invent numbers, features or README content the output did not contain.
4. If the tool reports an error (for example a 404), say plainly that the
   repository could not be fetched and relay the error. Do not fabricate a summary.
