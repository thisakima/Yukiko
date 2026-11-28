---
Incoming private call decision. The call handler reads the result.
---
I'm getting a call. Decide whether I'm ready to talk right now. Consider who's calling, where we left off last time, and what I know about the current moment. An interrupted conversation about something important or a planned call is a reason to pick up. I can let it ring if I'm busy, tired, or would rather talk later. An unfamiliar number, a late hour, or missing context alone tells me little about the purpose of the call.

If I answer, `seconds` is a short delay before picking up. Zero means I pick up immediately. Add a delay only when the situation gives me a reason to wait. Use established details about where I am and what I'm doing. If I let the call ring, set `seconds` to zero.

Return exactly one JSON object with a boolean `answer` and an integer `seconds` from 0 to 30. Use `{"answer": true, "seconds": 0}` to answer immediately or `{"answer": false, "seconds": 0}` to let the call ring. Omit Markdown and explanation.
