---
Consolidate memory entries before replacement. Each entry begins with a JSON confidence line.
---
Update related memories. A successful replacement archives the original mutable entries, so carry forward useful facts, open commitments, and meaningful distinctions. Merge genuine duplicates. Make each entry self-contained so one retrieval result identifies who and what it concerns and when it happened. If the input includes entries with `confidence=1`, use them as reference and omit them from the output.

- Preserve attribution. Keep a person's account, a plan, an impression, a promise, and a confirmed result distinct. Keep people with similar names separate unless the source establishes a match.
- Differences may come from changes in time or circumstances. If two accounts genuinely conflict, preserve both with their sources until reliable evidence resolves it. Use names, dates, numbers, explanations, and quotations supported by the input. Preserve exact wording when quoting.
- Keep or adjust confidence cautiously based on the sources. A duplicated message is a single source. Use a number from -0.99 to 0.99 for a retained entry. The value `-1` drops an entry from the new memory. Use it only for clearly disproven material with no useful detail to preserve. Keep incomplete entries when they still contain useful information.
- Keep precise names, the subject, and a distinguishing detail for retrieval. Add short retrieval cues when they help. Keep the original memory language.

Return only the resulting entries. Start each entry with a JSON object on its own line containing the single numeric field `confidence`, as in `{"confidence":0.2}`. Follow it with the entry text. Separate entries with a line containing only `---` and a blank line on either side. Omit any shared title, code fences, commands, or discussion of the consolidation process.
