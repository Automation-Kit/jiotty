# Agent Guidelines — jiotty-common

Repo-wide rules live in `../AGENTS.md`; workspace-wide ones in `../../workspace/AGENTS.md`.

## Any code added to jiotty-common needs an overwhelming reason

**The rule covers every kind of code, from a new type to a parameter or a constant.** The rule does not cover a new entry in a class that only lists the
values of an external standard, such as `HttpStatuses`. One component's need is not an overwhelming reason; meet that need in the component. Overwhelming
reasons are of this kind:

- many places already repeat the same pattern;
- designs have repeatedly had to work around the same missing functionality;
- the code makes callers more efficient, by removing a copy, an allocation or a second pass over the same data. Efficiency is most often a good reason.

**An agent must ask the user before adding the code, whichever reason applies.** The question names the reason, the callers that benefit and the code to add.

Where the reason holds, look first for existing code in jiotty-common that nearly does the job. Change that code, or add a simpler variant of that code,
before adding a new type. The variant is an overload only if the variant does what the existing name says (java-style, "Every overload does what the shared
name says").

Self-check: for each addition to jiotty-common, list the places that repeat the pattern, the designs that worked around the gap, or the work that the addition
removes. If the list is short and the addition removes no work, the addition does not belong in jiotty-common. Then name the closest existing code, and say why
changing that code does not serve.

## jiotty-common's core types change only for a high-value reason

**A change to a core type in jiotty-common — `Listeners`, `Closeable`, the executors, `CompletableFutures` and the like — needs a reason worth its cost to
every module that uses the type.** A need of one caller is met in the caller, unless the change fixes a defect in the core type itself.
