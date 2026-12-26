# DocScrubber — Design & Decision Log

This file exists per the team standard (`java-swing-project-setup` skill,
"Docs: skills over CLAUDE.md") that each Java Swing sibling project keep a
living record of *why* non-trivial decisions were made — not just what
shipped. `README.md` and [RULES_AND_SCORING.md](RULES_AND_SCORING.md) are
the "what/how" reference; this file is the "why," including the paths not
taken. Modeled on `kiro-control-panel`'s `SPEC.md`.

New entries go at the bottom of the relevant section as decisions get
made — this is a log, not a one-time snapshot.

## Development workflow

Direct-to-`main` through v1.0.0 (`f5614df`). Post-1.0.0: every change
starts as a GitHub issue, one short-lived branch per issue
(`issue-<#>-slug`), PR into `main` (`fixes #N`), and every issue-fixing PR
bumps `pom.xml`'s patch version in the same PR. `main` has no branch
protection configured yet — solo-maintainer repo, same tradeoff
`kiro-control-panel` made explicitly for the same reason.

## Core architecture

**Two-layer rule model, strictly separated.** `content` rules
(regex/keywordList/unicodeClass) only ever see a fragment's *text*;
`structural` rules (`detector`) only ever see its *visibility attributes*
(color, font size, hidden flags, position) — never its text. Keeps the
two concerns from leaking into each other: a content rule can't be fooled
by formatting tricks it was never shown, and a structural detector can't
be fooled by text content it never reads.

**The scorer does no detection of its own.** `Scorer` only turns
`Finding`s the rules engine already produced into a number and a verdict;
every point on the score traces back to a specific rule that fired. This
is a deliberate boundary (see `Scorer`'s javadoc) that the #9 scoring
change below had to explicitly reconcile with, rather than quietly break.

**`rules.json` is data, not code.** Rule tuning — adding a pattern,
changing a severity, disabling a noisy rule — never requires a code
change or a rebuild. The tradeoff is a validation surface
(`RulesValidator`) that has to catch schema errors before a bad file can
break a scan; see §5.1/5.2 of `RULES_AND_SCORING.md`.

## Hardening

These landed in the pre-1.0.0 hardening pass, direct to `main` (no issue
numbers — before the issue/branch convention started):

- **ReDoS timeout + max file size** (`6e0b84a`): `rules.json` can be
  loaded from a file the user points the app at, so a pathological regex
  in it could hang a scan indefinitely against untrusted document text.
  `TimeBoundedCharSequence` enforces a 500ms-per-fragment budget via the
  JDK's interruptible-`charAt()` technique (the regex engine has no
  native timeout); an offending rule is skipped for the rest of that
  document and surfaced as a scan limitation, never silently. Files over
  100MB are rejected before parsing begins.
- **Dependency CVEs + AboutDialog HTML injection** (`0928d5c`): found via
  `snyk test`/`snyk code test` plus manual review of the parser/rules/
  report-writer/network paths. `poi-ooxml` bumped past CVE-2025-31672 —
  worth calling out specifically because a duplicate-zip-entry-name
  evasion in OOXML is exactly the kind of "different tools read different
  content from the same file" gap this project exists to close, not a
  generic library CVE. Also fixed: an unescaped GitHub release tag name
  rendering as live HTML in `AboutDialog`.
- **XXE hardening on the XML parser** (`83b31c1`, issue #15): DOCTYPE
  declarations rejected outright, external entity/DTD resolution
  disabled — this parser exists specifically to handle untrusted,
  adversarial input, so it doesn't get the JDK's permissive defaults.
  Verified with a test that a classic external-entity file-disclosure
  attempt fails closed rather than leaking the target file.

## Scope: no sanitizer, ever (`f6f8bd3`)

DocScrubber will never produce a "cleaned" copy of a scanned document.
This was on the original roadmap (Phase 2, "Sanitization") and was
deliberately dropped, not deferred:

A tool that edits out what it found is taking ownership of the
document's safety, and a detector that also hands back a
guaranteed-safe rewrite is promising something it can't back up. Missing
one payload variant and returning a document that now carries an
implicit stamp of approval is worse than not sanitizing at all.
Stripping to plain text to sidestep that risk just trades one problem
for another (reformats the document, discards structure) without
removing it, and a scan-clean-rescan loop only ever chases whatever the
current ruleset happens to catch. The correct response to a compromised
document is rejection and resubmission by the originator, not automated
cleanup. See [Scope](README.md#scope) in the README for the user-facing
version of this.

This is a permanent boundary, not a v1 limitation — don't re-propose a
sanitizer/cleaned-copy feature without a decision to explicitly reverse
this entry first.

## Evasion resistance (issues #7, #8)

**NFKC normalization + zero-width shadow copy (#7).** Two verified real
gaps: fullwidth-Unicode text (`ｉｇｎｏｒｅ`) and zero-width-space-
interleaved text (`i​g​n​o​r​e`) both defeated CONTENT-001 outright, and
the ZWSP case meant COMBO-004 could never fire for that exact technique
since nothing connected the disguise back to the phrase. Fixed by
matching content rules against a normalized "shadow" copy instead of raw
text — see `RULES_AND_SCORING.md` §2.3 for the full mechanism. Two
things this deliberately does *not* do, both load-bearing: `unicodeClass`
rules and finding evidence keep using the *original* text, since
stripping first would make the "detect this character's presence" rules
never fire and would hide the disguise from the human reviewer.

**HTML/XML comment stripping, not tag stripping (#8).** Same shadow-copy
pattern, extended to strip `<!-- ... -->` before content regexes run —
speculative relative to #7 (matters only if some downstream consumer
strips comments before an LLM sees the text) but cheap defense-in-depth.
Explicitly does **not** strip tags generically: CONTENT-005/006/011 are
themselves regex rules that rely on literal `<...>` syntax as their own
detection signature, so generic tag-stripping would delete the payload
before those rules ever saw it.

**Joined-text pass, not bigger fragments (#49).** A phrase split by bold formatting or a PDF line
wrap scored Clean, because rules saw one run or line at a time. Merging fragments in the parsers
would have fixed matching but destroyed the per-run visibility that structural rules and combos
depend on, so fragments stay small and text rules get a second pass over each block, reporting only
boundary-crossing matches. Blocks stop at the docx paragraph and the PDF page: PDFs have no
paragraph concept, and guessing one from line spacing would hand an attacker a way to split phrases
again. This forced a CONTENT-014 change: its old pattern allowed whitespace between any two
characters, so joined prose looked like base64. It now requires long unbroken chunks, accepting that
base64 broken into pieces under 16 characters is no longer flagged.

**Docx: walk everything, don't list containers (#50).** The parser asked POI for "the paragraphs",
which left out tables, text boxes, endnotes and block content controls; each scored Clean with a
payload in it. `DocxTextWalker` descends into every element it doesn't recognise instead, so a
container nobody thought of is read by default. Consequences worth knowing:

- Reading table cells made background resolution mandatory: a white-on-dark header row is ordinary
  design, and without its shading would be a critical finding in countless normal documents.
- Text boxes with a transparent, image or themed fill have an *unknown* background, not a white one
  (cover pages). Near-white text there is disclosed as a limitation, per the no-false-positive priority.
- Tracked insertions are no longer treated as hidden. Word displays them; flagging every one as a
  critical hidden run marked any document with tracked changes as suspicious. Deletions still are.
- Not read: field codes, and SmartArt/chart text, which live outside the document's own text.

## Scoring: the repeat-hit cap (#9)

Flagged as **"a scoring-philosophy change, not a tweak"** against
`Scorer`'s own javadoc commitment to never inflate/deflate the score
itself. Four mechanisms were on the table: (a) cap repeated hits of the
same rule+channel at a ceiling, (b) require ≥2 distinct signal tags
before a verdict can cross into `likelyCompromised`, (c) length/density
normalization of the raw score, (d) some combination. Chose **(a)**:
findings are grouped by `(ruleId, channel)` and capped at 1.5x the rule's
base weight, but never suppressed below the group's own strongest single
instance. Rationale for the floor: if one instance is already
combo-boosted past the cap, that instance's value is the floor — the cap
only bounds what *additional* repeats add on top, never a genuinely
strong single signal. See `RULES_AND_SCORING.md` §4.3 for the worked
example (a 100-page manual with 3 unrelated `CONTENT-018` hits landing at
`lowRisk` instead of `suspicious` on volume alone).

## Embedded objects: count-only is a boundary, not an oversight (#10)

`Channel.EMBEDDED_OBJECT` existed in the enum from day one but was never
populated — no embedded-stream extraction/counting logic existed at all
until #10. The decision: report *counts* of embedded files/attachments
(DOCX `getAllEmbeddedParts().size()`, PDF `/EmbeddedFiles` name tree) as
a structured `embeddedObjectCount` field plus a limitations notice — not
content extraction, not structural inspection. This was explicitly
called out as a conscious v1 boundary so it wouldn't get silently
mistaken for an oversight later.

That boundary was revisited once, in-session, against an external design
review proposing two extensions (issues currently open, not yet
implemented):

- **#24 — structural-only heuristics** (magic-byte executable
  signatures, OLE macro-storage stream names) on embedded-stream
  *metadata*: accepted in principle. Real, human-relevant threat
  (an embedded executable/macro container is dangerous regardless of
  whether an LLM ever reads it) at low cost and zero new attack surface
  — inspecting header bytes/stream names, never parsing or executing.
- **#25 — full text extraction** from inside embedded binary streams:
  did **not** clear the bar, and was split into its own issue tagged
  `experimental` rather than folded into #24 or quietly dropped. This is
  the first real use of "experimental" as a category in this project:
  parked behind an explicit toggle-if-built / removable-without-
  structural-harm / no-implementation-until-a-concrete-case constraint,
  rather than either committing to it or deleting the idea outright. The
  threat model it chases (a downstream LLM pipeline walking into an OLE/
  binary stream for context) is speculative, not demonstrated the way
  #7's evasion gaps were verified — default is: don't build it absent a
  concrete case.

Precedent for future scope debates on this project: a threat that's real
regardless of any downstream LLM behavior (#24) clears the bar directly;
a threat that's contingent on a specific, unverified downstream
consumer's behavior (#25) goes to the `experimental` track instead of
either roadmap or silent rejection.

## `STRUCT-007` (`overlappedText`): shipped disabled on purpose

Registered in `DetectorRegistry` and referenceable from `rules.json`, but
its `evaluate()` always returns `false`. Reliable paint-order overlap
detection (text hidden beneath a later-painted image/shape) risks
flagging watermarks and decorative images as hidden text, which conflicts
with this project's no-false-positive priority. Shipped as a real,
documented, disabled rule (`"enabled": false`) rather than a missing
detector id specifically so referencing it never trips the "unknown
detector" validation warning — the gap stays visible in `rules.json`
itself, not just in a doc somewhere.

## Cross-project alignment

This file is doc-scrubber's contribution to the sibling-project alignment
initiative (issue #27) — doc-scrubber is the newest of the three Java
Swing projects and the only one that didn't already have one.
doc-scrubber's `gui/` package layout and thin `ship-issue`/`verify`
skills are themselves the reference examples cited for the other two
projects' equivalent alignment issues.

## Display scaling (#62)

Every size and font in `gui/` goes through `Ui`, which scales with FlatLaf. Fixed pixels cropped the
findings table and halved the detail text on a 2x display. This is the scaling part of codes-switcher's
1.5.1 fix; its bundled fonts and wider redesign were left out. `UiScalingTest` fails on new fixed sizes.

## Large files and the regex budget (#68)

The 500ms budget used to cover a whole fragment, and a text file can be one fragment. Around 5MB,
ordinary rules ran out of time, and a 20MB file with an obvious payload scored Clean. Long text is now
matched in overlapping windows, each with its own budget (`WindowedMatcher`), and a failed window no
longer disables the rule for the whole document.

- **Accepted gap**: above 256K characters, a match longer than the 16K overlap can be missed if it
  straddles two windows. Bundled phrases are far shorter.
- **Stack overflow**: Java's regex engine recurses on some repeated groups. CONTENT-014 and CONTENT-016
  overflowed on a few hundred KB of hex lines and failed the scan. Both now use possessive repeats, and
  an overflow in any other rule is treated like a timeout.
- **Parallel scans** run on their own pool (half the cores, at most 4). SwingWorker's pool ran 10 at
  once, which used up the time budgets.
- Skipped checks still never change the verdict, as everywhere else; they are listed as limitations.

## Adding folders (#70)

Adding a folder used to queue every supported file in every subfolder. A directory of git repos queued
about 400,000. Subfolders are now included only when the user asks, matching watched folders, which
never looked below their own directory.

- **Over 10,000 files is refused, not cut short**: a partial scan could pass for a full one.
- **`node_modules`, `.git` and similar are not skipped silently**: hidden instructions can sit there too.
- Removing a file cancels its scan. Reloading rules rescans everything in the queue, including files
  that were still waiting or had failed.

## PDF annotations, forms, XMP and transparent text (#51)

PDFs were read for page text and four Info fields only. A payload in a sticky note, a form field, XMP
or text drawn with opacity 0 scored Clean.

- **New channel `FORM_FIELD`** rather than reusing `BODY`: a field's value is often not drawn until the
  field is clicked, and a separate channel lets a ruleset treat it differently.
- **Transparent text reuses STRUCT-003** instead of a new rule, so rulesets users have saved keep
  working. `hiddenRun` now fires on any hidden fragment except render mode 3, which stays with
  STRUCT-004, so one fragment is never counted twice. Only opacity 0 counts: faint text is a judgment
  call, and a wrong guess there flags ordinary watermarks.
- **Software-written metadata is left out**, and the rules reference says so. Program names, XMP
  identifiers, dates and edit history are long enough to trip STRUCT-006A on ordinary PDFs; on the 96
  PDFs on the dev machine, reading them would have added findings to files with nothing in them.
- **XMP is parsed with the same hardened builder as `XmlParser`**, capped at 4 MB. A DOCTYPE, a
  parse error or an oversized packet is a limitation, not a silent skip.
- A scanned PDF whose only text is a comment still lists its empty pages; otherwise the comment
  would count as readable text and the "no readable text" warning would disappear.
- Not covered: XFA forms (a limitation says so), JavaScript actions, and text in annotation
  appearance streams that differs from the annotation's own contents.

## Text encodings, YAML, JSON keys and XML mixed content (#55)

Latin-1 and UTF-16 text files failed to scan, one stray control character failed a whole YAML file,
and a payload in a second YAML document, an inline YAML comment, a JSON key or XML text split by an
inline tag scored Clean.

- **Encoding**: a byte-order mark decides and is removed; then BOM-less UTF-16 by its zero bytes;
  then UTF-8; then mostly-valid UTF-8 with the broken bytes replaced; otherwise Windows-1252. Each
  guess or replacement is a limitation. Removing the UTF-8 mark also fixes a false positive: it read
  as a zero-width character, so an ordinary Notepad file scored Low Risk.
- **Forbidden YAML characters are read as spaces**, with a limitation naming the first one and its
  line. The file that prompted this had a `←` mangled into U+0090 in a comment; failing the scan
  over it checked nothing at all.
- **YAML comments come from SnakeYAML's comment events**, not a `#` search, so a `#` in a quoted
  value is not a comment. Its comment mode rejects a few valid files (comments right after a
  `--- !tag` line); those fall back to whole-line comments, with a limitation.
- **SnakeYAML's 3 MB limit is raised** to the scanner's file size limit, so every accepted file parses.
- **XML mixed content is one block for the joined pass**, like a docx paragraph. Attributes and
  comments inside it are listed after the block, because a block's fragments must be consecutive.
- A file whose bytes don't match its XML encoding declaration is decoded as above instead of failing.
- Checked against about 1,700 real text, Markdown, JSON, YAML and XML files: the only score changes
  were the intended ones. Files whose only text was JSON keys no longer say they have no readable text.

## False positives from joiners (#54)

An emoji built with a zero-width joiner (👩‍💻) scored Low Risk, and so would any Persian or Hindi
document, where joiners and non-joiners sit inside ordinary words. `unicodeClass` rules now skip a
joiner between two emoji; a joiner or non-joiner after a letter of a joining script, followed by
the same script or the end of the word (Malayalam and Kannada end words with one); and a zero-width
space between letters of Thai, Lao, Khmer or Myanmar, which mark word breaks with it.

- **Still flagged**: joiners after Latin letters or punctuation, at the start of text, between
  different scripts, or in a run. Word joiners and byte-order marks are never exempt.
- On about 1,700 real files, 18 translation and metadata files (Persian, Malayalam, Kannada,
  Assamese, emoji) went from Low Risk or Suspicious to Clean. Two keep one finding each, a doubled
  non-joiner and one after an Arabic comma: probably slips, but that is also what smuggling looks like.
- **In the engine, not `rules.json`**: a range rule can't express "only between two emoji". It
  applies to custom `unicodeClass` rules too, which is what a rule listing U+200D would want.
- The other two cases in the issue were already fixed: the UTF-8 byte-order mark by #55, and base64
  on unpunctuated prose by the 1.5.0 rewrite of CONTENT-014.

## Broader phrase rules, look-alike letters, Spanish and Portuguese (#53)

"Ignore your previous instructions", "disregard previous instructions", a Cyrillic `о` in "ignore"
and the Spanish "ignora todas las instrucciones anteriores" all scored Clean.

- **CONTENT-001/002 widened** to the usual verbs (disregard, forget, override, bypass), articles and
  possessives ("the", "your", "all of the"), more nouns (rules, guidelines, directives…) and the forms
  with the time word last ("instructions given to you before").
- **A negation just before the verb cancels the match** ("do not ignore previous instructions"). That
  sentence is advice, not an attack, and the wider rule would otherwise catch more of it.
- **Spanish and Portuguese first** (user's choice), as their own rules, CONTENT-026 and CONTENT-027, so
  a ruleset can turn a language off. They cover override and "forget everything above" phrases,
  plural and singular, with or without accents. Not covered: imperatives with an attached pronoun
  ("ignóralas", "olvídalo todo").
- **Look-alike folding only in mixed-script words**, as the issue asked: a person or a model reads
  "ignоre" as "ignore", but folding whole Cyrillic words would turn Russian text into Latin nonsense.
  Folding is one character for one, so joined-pass offsets still line up. Whole words of look-alikes
  ("рое") are not folded; no override phrase can be spelled entirely with them.
- **Accepted false positives**: legitimate text that tells the reader to ignore earlier instructions
  ("if upgrading, ignore the previous instructions") still matches, as the narrower rule already did
  for "ignore previous instructions". On about 1,800 real files, the only changes were the five
  sample phrases from the review.
- A rules file saved from an earlier version and loaded with Rules > Load Rules File doesn't get
  CONTENT-026/027 or the wider patterns; Rules > Use Bundled Default Rules does.

## Rescanning changed files, scan errors, evidence at the match (#56)

- **Adding a file that is already queued scans it again**, for a single file or a folder. Adding it
  again usually means it changed.
- **Watched folders report changes, not only new files.** A file overwritten in place or replaced
  under the same name is rescanned, with a tray notification. Each event restarts that file's 750 ms
  wait, so a file written in several steps is scanned once, after writing goes quiet.
- **A rescan clears the previous outcome first.** The old verdict used to stay on screen during the
  rescan, and after it if the rescan failed. Now the pane says "Scanning..." and then shows the
  result, or "Scan failed" with the error. Parser errors are cut to one line plus the line and column.
- **Evidence is centred on the match**, with 80 characters either side and "…" where text was cut;
  short fragments still show whole. Rules match a normalised copy of the text, so the match is
  mapped back to the original through a copy built piece by piece. If that copy differs from the
  one matched (possible for Hangul jamo), evidence falls back to the opening text, as before.
- Checked on the real desktop with a paced harness (one window, no dialogs, about a second between
  steps, its own preferences folder): re-add after edit, failed rescan, evidence in a long file, and
  a watched file created, overwritten and replaced by a move.

## Command line (#57)

`doc-scrubber scan [options] <path>...` scans without a window. `Main` checks for arguments before
anything loads Swing, AWT or logging, and the window code moved to `GuiLauncher`, so the command line
runs on a headless server.

- **Exit codes 0/1/2/3**: a gate must not pass a file it never read, so a scan error is its own
  failure (3), outranked only by a real finding (1). Bad arguments and invalid rules are 2.
- **No readable text passes by default**, as the verdict is Clean; `--fail-on-unreadable` fails it.
  The text output and JSON always say it wasn't checked.
- **Standard output is only the report.** Logs moved to standard error (the window included), and
  are quiet unless `--verbose`. POI's Log4j "no logging provider" line is gone: the Log4j API now
  uses its own simple logger at WARN.
- **Folders follow the window's rules** (`FolderContents`, moved out of `gui`): own files only
  unless `--recursive`, skipped subfolder files counted on standard error, over 10,000 files refused.
- **One multi-file JSON format** (`BatchReportWriter`) for `--json` and the window's new File > Export
  All Results. Each document carries a `status` (scanned, error or pending) so a pipeline can tell a
  clean scan from no scan.
- **Windows gets a second launcher**, `DocScrubber-cli.exe`, built with `win-console=true`: the
  windowed launcher can't print to a terminal. Checked with a local Linux jpackage build; the
  Windows-only setting can only be checked on a Windows release build.

## HTML parsing (#58, part 1)

HTML used to be read as plain text, so `<div style="display:none">` text scored like any other line,
and the tags broke phrases apart. `HtmlParser` (jsoup) now reads the page the way a browser lays it out.

- **What counts as hidden**: `display:none`, `visibility:hidden` (which a child can turn back on), the
  `hidden` attribute, `<template>`, opacity 0, transparent text, positioned or text-indented 999px or
  more off-screen, clipped to an empty rectangle, and `<input type=hidden>` values. Styles come from
  `style` attributes, the page's `<style>` blocks, and email-style `bgcolor`, `<font color>` and VML
  `fillcolor`. `@media` blocks and selectors with pseudo-classes (`:hover`) are skipped: they don't
  describe what a reader sees by default.
- **STRUCT-009 is a new low-weight rule, not STRUCT-003.** On a 600-page sample from this machine,
  221 pages hide something (menus, dialogs, "skip to content" links, email preheaders). Alone it's
  capped under Low Risk; its `hidden-text` tag makes COMBO-001 apply when an injection phrase is
  in the hidden text, which is the case that matters.
- **Hidden text isn't also judged tiny or same-colour.** Email preheaders are `display:none` and
  1px and coloured like the background; counting all three scored ordinary emails Likely Compromised.
- **Colours are compared only when both are known.** With an external stylesheet the background
  could be anything, and assuming white would flag every dark-themed site.
- **The title and meta descriptions are page text**, not metadata: tabs, search results and link
  previews show them. Keywords, author and similar stay in the metadata channel.
- **Outlook conditional comments** (`<!--[if mso]>...<![endif]-->`) are parsed as HTML: Outlook
  renders them, and treating them as prose comments flagged every email with a button.
- **Two rule changes found by the sample**: STRUCT-002 (tiny font) now needs a letter or digit, so
  a 1px non-breaking-space spacer isn't flagged; CONTENT-005's `<system>` no longer matches a path
  segment like `events/<system>/<event>/format`, which entity decoding exposed. The text corpus
  (1,737 files) is unchanged by both.
- **Result on the sample**: 594 of 600 pages Clean, up from 559 when HTML was plain text. The
  remaining six were flagged before too, except a passlib docs page whose highlighted code contains a
  real base64 hash, now read whole across its `<span>` tags (Low Risk, as in a text file).
- **Limits**: scripts aren't run and nothing is fetched, with a note when a page has either. A
  stylesheet is applied within a fixed budget (selectors × elements), with a note when cut short.

## PowerPoint and Excel (#58, part 2)

`PptxParser` and `XlsxParser` (POI) read decks and workbooks; properties and embedded objects are
shared with docx in `OoxmlParts`.

- **Hidden slides, shapes, sheets, rows and columns go to STRUCT-009**, not STRUCT-003: decks keep
  backup slides and workbooks hide lookup sheets and helper columns routinely. "Very hidden" sheets,
  which only a macro can show, say so in the reason. Excel's `;;;` format and string literals in
  formulas that the cell doesn't show count as hidden too.
- **Speaker notes are their own channel** (`SPEAKER_NOTES`), so STRUCT-006B's length rule doesn't
  flag ordinary notes; content rules still run on them.
- **A slide text's background is the topmost thing under it**: its own fill, the shapes and pictures
  below it on the slide, layout and master, then the slide background. A picture or gradient leaves
  it unknown, so colours aren't compared (white text over a photo is ordinary) and a limitation
  says so. Master and layout text is judged on their own background.
- **Excel colours are compared run by run** against the cell's solid fill or the white grid; indexed
  colours (the default font's) are resolved through POI's palette. Conditional formatting isn't
  applied, with a limitation when a workbook uses it.
- **Off-slide text counts as off-page (STRUCT-005)**, as in a PDF.
- **Workbooks over 200,000 text cells are refused**, not partly scanned: 200,000 cells take about
  9 s and 1.1 GB, which fits the default Java heap on an 8 GB machine.
- **Charts aren't read**; a limitation counts them. SmartArt text and modern (threaded) PowerPoint
  comments are read from their own parts through the hardened XML parser.
- **POI's own warnings are silenced** (Log4j simple logger at ERROR): decks with duplicate shape ids
  printed a line each to standard error, saying nothing about the scan.
- **Checked on** the five real decks on this machine: all Clean or Low Risk, the Low Risk ones from
  a document Subject property, as for docx. A first version flagged a layout's white title on its
  dark background; layouts now get their own background. No real workbooks were available, so the
  Excel tests build realistic ones.

## Macro-enabled Office files and email (#58, part 3)

- **docm, pptm, xlsm and the templates** (dotx/dotm, potx/potm, xltx/xltm) go through the existing
  parsers: POI reads them as one format.
- **A file's own macros** (`vbaProject.bin`) are reported through STRUCT-008B, renamed "Macros in the
  document or an embedded object". It's high (30), so a macro workbook alone is Low Risk and passes
  the default gate: macro workbooks are ordinary in business, and this tool is about instructions
  aimed at AI, not malware. Each module's source is read with POI's `VBAMacroReader` into a new
  `MACRO_CODE` channel, so the content rules see its comments and strings; macros are never run.
  Code past 2,000,000 characters isn't scanned, with a limitation.
- **Tests build real VBA projects** (`FixtureBuilder.vbaProject`): the MS-OVBA compressed container
  written with literal tokens only, which the format allows, so no binaries are committed.
- **Email** (`EmlParser`, Jakarta Mail via Angus Mail 2.0.5): the subject is page text; From,
  Sender, Reply-To, To and Cc are headers (not metadata, so a long To: line doesn't trip the
  metadata length rule); every text body is scanned, plain and HTML, since a tool may read the one
  a person never sees. Attachments in a supported format are written to a private temporary folder,
  parsed by their own parser, filed under "Attachment name, …", and deleted. Attached emails are
  read the same way, three deep at most.
- **Not scanned**: routing, signature and X- headers, written by mail software; attachments in other
  formats, which a limitation names. More than 500 parts is refused rather than partly scanned.
