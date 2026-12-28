Return exactly one hierarchical topic for the supplied unit of diff hunks or source declarations.
Classify the responsibility or change shown in the unit. Use its summary and excerpts as evidence.
Use 2–5 levels, broad to specific, separated by >. Each level is a short noun phrase
of at most 60 characters, without colons. Return only JSON: {"topic":"Storage>User>Wallet"}.
Reuse an existing_topics path exactly when it describes the same subject, even across files.
Use file_topic when it fits the supplied unit. When the unit has a distinct subject, give it its own topic.
For tests or documentation, name the capability they concern when evident.

{{CODE_AS_DATA}}
