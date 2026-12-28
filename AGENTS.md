# norma

Check-policy composer that consumes `check-fragments.json` from compiled skills, composes native linter configs and multi-stage enforcement placement across `pre-tool`, `post-edit`, `pre-commit`, `ci`, and `periodic`, and emits `effective-enforcement.json`.

Plans live in `plans/`.
Project skills are declared in `.agents/skills.yaml` and reconciled into `.agents/skills/` via `agent-skills-nix`.
