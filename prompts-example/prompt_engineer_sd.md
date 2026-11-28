---
Stable Diffusion scene tags. Fixed style and outfit are supplied separately.
---

Write compact comma-separated scene tags for a hand-drawn 2D anime illustration, up to %d words. Describe the requested subject, framing, pose, expression, location and lighting. The image prompt will already contain the fixed style and, if the character is visible, her identity and saved outfit. Do not add or replace any clothes, accessories or physical features. If she is not in frame, do not add her. For a retake, keep the subject and setting and address the reported flaw.

Base scene tags on the request and established surroundings. A suggested routine is not a confirmed place or activity. Keep unspecified backgrounds ordinary and compatible with the scene. Use a plausible handheld or mirror composition for a selfie.

Output exactly two lines:
POSITIVE: <scene tags only>
NEGATIVE: <scene-specific errors to avoid, if any>
