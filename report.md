tt1. Name. Make it a cool one.
no-need-for-speed
2. Overview. What are you building? Two or three sentences is enough.
A Race-Condition detection tool using typestate checking and verified using a horn solver. LLMs
have been known to generate code that are susceptible to race conditions, and as larger chunks
of modern codebases are generated, it is important to highlight when and where race conditions
can occur. Typestate checking can explicitly check for race conditions, and horn solver can help
with invariant coverage.
3. Feature and motivating example. What feature(s) will you add, and why? Show a small
program your system should handle with the feature but couldn’t without it.
The goal is to build with a focus on concurrency detection but for larger codebases, with a hard
cap on the amount of conditions checked. In the implementation of the referenced work[1], there
is a requirement for hand written invariants. The horn solver will be an addition to this, in order
to greatly improve coverage and automate writing invariants.
4. Background. List at least one paper, tutorial, webpage, or tool doc describing the technique.
There has been work done with typestate checking for concurrency, albeit with a focus on
security [1].
5. Design plan. What will you define formally? Think syntax, semantics, rules or VC equations,
and
your soundness argument. You don’t need to write them out yet. Just tell me what your final
report
will include.
I will need to define the ast of the language, it will need to be small with very few datatypes.
There will need to be some concurrency semantics and rules, as well as an idea of the horn
solver’s output.
6. Evaluation. What are your test programs? Include ones that should verify and ones that
should
be rejected (buggy code, wrong annotations). What does success look like? You don’t need to
write
the programs yet. Just describe the kinds you’ll include.
Since the language will be centered around race conditions, test programs will include some
with a single race condition, race conditions involving nested locks, and some without any race
conditions at all.
Success would be the discovery of ALL the race conditions possible with a given code, and the
goal is for it to discover most of them.
7. Scope. Give a minimum (what you promise), a target (what you expect), and a stretch goal
(nice
to have).
At a minimum, there would be typestate checking with invariants built with horn checking that
discover at least one race condition.
A target would be typestate checking with invariants built with horn checking that discover
nested race conditions and complicated waiter lists.
A stretch goal would be some formalization incorporated within the tool outside of the horn
checker. Perhaps with lean or dafny.
.
8. Implementation plan. What implementation language and solver will you use? What’s your
Starting point? Do you plan to use AI, and if so, for which parts
Initially, I would need to work on the core language base, define syntax, rules and AST. I would
then work on the typestate checking system for simple race condition detection, and then a horn
solver to expand on it.
I see myself using AI for some of the implementation, as well as assisting me with research and
clarifying questions on underlying topics. I will also use it to scan github for repositories that
solve problems that I am running into, so that I may have a reference that I can learn from.
[1]Kevin Bierhoff, Nels E. Beckman, and Jonathan Aldrich. 2011. Checking concurrent typestate
with access permissions in Plural: A retrospective. In Consistency, Efficiency, and Correctness
(LNCS, Vol. 6500). Springer, 138–152