# Voice matching benchmark

The T2 benchmark grades the on-device `ProductRanker` against a versioned JSON
corpus. It runs as part of the Android JVM test suite and reports top-1, top-3,
and mean reciprocal rank (MRR).

## Corpus format

The test asset is `android-native/app/src/test/resources/voice-benchmark/corpus.json`.
Its top-level fields are:

- `schema_version`: currently `1`;
- `privacy_mode`: how the examples were collected and retained;
- `products`: the fixed candidate catalog (`id`, `name`, `aliases`);
- `cases`: labelled examples with a stable `id`, transcribed `utterance`,
  `expected_product_id`, BCP-47 `locale`, and `noise_condition`.

The loader rejects unsupported versions, empty fields, duplicate IDs, and cases
whose expected product is absent from the embedded catalog. Unknown JSON fields
also fail loading so accidental schema changes cannot silently alter a run.

## Running it

From `android-native/`:

```powershell
.\gradlew testDebug --tests "com.darius.listmanager.benchmark.ProductRankerBenchmarkTest"
```

The test prints one machine-readable line:

```text
VOICE_BENCHMARK total=5 top1=1.0000 top3=1.0000 mrr=1.0000
```

The corpus currently contains five hand-written synthetic smoke cases and one
operator-confirmed S25 transcript from the deliberate M0 voice test. This is not
enough to establish the T2 baseline and must not be used to choose production
weights or set the accuracy target.

The weight-sweep harness evaluates baseline weights plus configurable variations
for all eight `ScoringWeights` fields. It ranks candidates by top-1, then MRR,
then top-3, and prints the leading candidates with `VOICE_WEIGHT_SWEEP` lines.

## Privacy policy for EX-19

The corpus uses **operator-confirmed text-only transcripts and retains no audio**.
Each accepted example contains only the recognizer output, expected product ID,
locale, and a broad noise label. Collection is manual from an explicitly chosen
debug or Preview run; production builds neither persist transcripts nor include
their content in logs. Do not add names, account details, free-form conversation,
or any example that was not deliberately dictated for this benchmark.

EX-19 still needs tens of labelled examples per noise condition. Only then should
EX-21 publish the baseline and set a top-1 target; EX-23 may tune weights and
enable a regression threshold after that measurement.

Append a deliberately dictated, operator-confirmed sample with:

```powershell
python tools/voice_corpus.py `
  --corpus app/src/test/resources/voice-benchmark/corpus.json `
  --id real-s25-shop-floor-001 `
  --utterance "transcript returned by Android" `
  --expected-product-id 1 `
  --noise-condition shop-floor `
  --confirmed-text-only
```

The tool validates the privacy mode, case ID, product reference, and noise label,
then replaces the JSON atomically. It never accepts an audio path or recording.

## Synthetic training pairs

`android-native/tools/generate_voice_training_data.py` creates deterministic
Romanian utterance-to-product examples for retrieval and reranking experiments.
It accepts either a JSON catalog with a `products` array or a read-only SQLite
catalog and selects only `id`, `name`, and `aliases` from the `products` table.
It does not ingest audio, transcripts, sessions, accounts, or other user data.

From `android-native/`:

```powershell
..\backend-fastapi\.venv\Scripts\python.exe tools\generate_voice_training_data.py `
  --catalog app/src/test/resources/voice-benchmark/corpus.json `
  --output training-data/voice/synthetic-v1.json `
  --positive-count 2500 `
  --negatives-per-positive 2 `
  --seed 240513
```

The output is not kept in git: `training-data/` is ignored, so run the command
above when you need the file. It contains 2,500 positive pairs and two hard
negatives for each positive, for 7,500 rows in total. Templates vary commands,
quantities, diacritics, digit quantities, and common ASR spacing. Negative
candidates prioritize products from the same family and variants that differ by
numeric package attributes. Train, validation, and test products are disjoint,
so a product cannot leak across splits. A unit test generates the complete
dataset twice and fails if the output changes between runs or the counts drift.

The command above uses the four-product benchmark fixture. It validates the
data pipeline but has too little catalog diversity for training or an accuracy
claim. Before a model experiment, generate the file from an approved catalog-only
JSON or SQLite export and review the class and split distribution. Keep the
operator-confirmed real transcript corpus separate and untouched as the final
evaluation set; synthetic rows may warm-start training and hard-negative mining,
but must not be counted as real recognition evidence.

## Experiments, November 2026

**Read this first.** No new real speech was recorded. The EX-42 slice is hand-written and
the EX-39 and EX-40 corpus is a seeded model of recognizer mistakes over 25 seed products.
These results can rule a change out, but they cannot prove real-shop accuracy. Repeat them
on the real corpus once EX-19 has collected it.

Each run prints machine-readable lines:

```powershell
.\gradlew testDebugUnitTest --tests "com.darius.listmanager.benchmark.*"
```

### EX-42: quantity and price parsing

`QuantityParsingBenchmarkTest` uses a hand-labelled slice of 36 session phrases and 17
inventory lines.

| Parser | Before | After |
| --- | --- | --- |
| Session quantity (`SpokenQuantity`) | 25/36 | 36/36 |
| Inventory line (`InventoryLineParser`) | 11/17 | 17/17 |

Every miss was a number in words. Above ten, words were not understood at all, and "două
sute" parsed as 2 rather than 200. Inventory lines did not understand number words at all,
though the recognizer returned the one real transcript that way.

**Kept.** The slice is now a regression gate. Its 100% only means the known gaps are closed:
the slice and the fix have the same author. `segmentLines` still needs digits to split
several inventory lines from one breath.

### EX-40: N-best depth

| Hypotheses used | Top-1 | Auto-add rate | Wrong auto-adds |
| --- | --- | --- | --- |
| 1 | 89.7% | 1.5% | 0 |
| 2 | 90.8% | 2.7% | 0 |
| 3 | 91.9% | 3.5% | 0 |
| 4 | 92.8% | 4.6% | 0 |
| **5 (shipped)** | **94.4%** | **5.1%** | **0** |

**Result: keep 5.** Accuracy has not plateaued within the 5 hypotheses the app asks for, and
no extra wrong auto-adds appeared across about 1,100 cases. Whether real recognizers return
useful alternatives this deep is what the synthetic corpus cannot say.

### EX-39: phonetic weight

| Weight | Top-1 | Auto-add rate | Wrong auto-adds |
| --- | --- | --- | --- |
| 0.0 | 93.3% | 3.0% | 0 |
| 0.4 | 94.1% | 4.3% | 0 |
| **0.8 (shipped)** | **94.4%** | **5.1%** | **0** |
| 1.2 | 94.7% | 8.8% | 0 |
| 1.6 | 95.0% | 14.6% | 1 |
| 2.4 | 96.0% | 41.4% | 15 |

**Result: drop.** Top-1 gains little, and scores are a plain weighted sum, so raising any
weight also inflates them past the fixed 0.82 auto-add threshold. At 2.4 that means 15 wrong
products added without asking, which is worse than a review prompt. Any retuning has to
adjust the thresholds or normalize the score at the same time. Romanian-specific rules in
`phoneticKey` were not tried: this corpus's noise model would only reward rules written to
match it.

### EX-38: on-device embeddings on another runtime

**Not run, and removed from the app in December 2026.** The runtime worked: ONNX Runtime
1.24.3 loaded through JNI on the S25 and passed the 16 KB check (see `M0-ONE-TRUNK.md`). No
model was ever packaged, so it only made the app larger. The history has it if a model earns
its place. A benchmark delta also needs a `model.onnx` and a real corpus to grade it, because
the synthetic one has no notion of meaning. Weigh it against the size cost: the B2 spec
estimates a 90 to 120 MB app, and alias learning from review picks is much cheaper to try
first.

### EX-41: alternative speech-to-text

**Not run; stays open.** A comparison on the benchmark needs recorded shop audio, and the
benchmark's privacy policy deliberately retains none. Until a consented audio set exists,
this is what is known from the code, and not a measurement:

| | Android recognizer (today) | Whisper through Groq (`/api/speech/transcribe`, backend only) | Whisper on the device |
| --- | --- | --- | --- |
| Works offline | Depends on the phone's language pack | No | Yes |
| Latency | Live partial results | Network round trip, no partials | Slow on mid-range phones |
| N-best alternatives | Yes, which the ranker uses | No | No |
| Cost | None | Per use | App size |
| Audio leaves the phone | Up to the phone's speech service | Yes | No |

**Provisional recommendation: stay on the Android recognizer.** Live partials and N-best feed
today's matching, and a shop's connection is not reliable. To settle it, record about 100
consented phrases in a real shop, then run all three on the same audio.

### Segmenting several products against a real catalog

The benchmarks above grade `ProductRanker.rank` on one product at a time. Cutting an
utterance into products (`ResolveSpokenProductUseCase.segment`) scores every word window
only against the products that share a word, a stem or the first three letters with it,
and against the whole catalog when none does. `SegmentationPrefilterTest` checks on an
invented catalog that this cuts 400 seeded utterances exactly as scoring the whole catalog
does.

The real catalog is not in this public repository. To measure against it, export the
products (`id`, `name`, `distributorId`, `aliases`) to a JSON array outside the repo and
point `LISTMANAGER_CATALOG_JSON` at it; `LocalCatalogSegmentationBenchmarkTest` is skipped
otherwise:

```powershell
$env:LISTMANAGER_CATALOG_JSON = "C:\somewhere\outside\catalog.json"
.\gradlew testPreviewUnitTest --tests "com.darius.listmanager.benchmark.LocalCatalogSegmentationBenchmarkTest" -i
```

It prints `VOICE_SEGMENT_PREFILTER` with how many utterances were cut the same both ways and
the time each took. Differences are printed with real product names, so keep that output
local. With the 3,196-product catalog from the S25 in November 2026: 400/400 the same,
164.6 s for the whole catalog against 10.7 s for the candidates on a desktop JVM.

## From the phrase to the list

The ranker can put the right product first and the list can still end up wrong: the phrase
may be cut in the wrong place, the catalog search may hide the product, or the app may add
something without asking when it should ask. `PipelineAccuracyTest` grades that whole path,
for the shopping list and for the inventory, on invented catalogs:

```powershell
.\gradlew testDebug --tests "com.darius.listmanager.benchmark.PipelineAccuracyTest"
```

Each case in `voice-benchmark/pipeline.json` names what was said and the products expected,
and records in `today` the grade it gets now, from best to worst:

| Grade | Meaning |
| --- | --- |
| `right` | Added what was said, asked where only the person can tell, or added nothing for a product the catalog does not have |
| `asked` | The product is among the suggestions: one tap more than needed |
| `miscut` | Cut into another number of products than were said |
| `lost` | A product that was said is neither added nor offered |
| `wrong` | Something not said, or another quantity of it, was added without asking |

A change that moves a case either way fails until `today` is updated, so its diff shows what
it did. Do not merge a change that moves a case to `wrong`.

### On the real catalog

`LocalCatalogPipelineTest` makes phrases from the product names in `LISTMANAGER_CATALOG_JSON`
(the same file as above) and counts how they end. It asserts nothing and is skipped without
the file. Per-phrase results go to `app/build/pipeline-accuracy/`, which stays local because
they hold real names. `guess` means another product with all the spoken words was added.

The first two or three words of a name and its size were "said", without supplier codes, so
these figures compare one version of the app with another. They are not the accuracy of real
dictation. Before any change, with 3,196 products in December 2026:

| Phrases | Right | Asked | Guess | Lost | Wrong |
| --- | --- | --- | --- | --- | --- |
| Name and size as written (300) | 134 | 121 | 9 | 15 | 21 |
| The same with misheard letters (300) | 74 | 142 | 7 | 66 | 11 |
| A size no such product has (293) | 161 | | | | 132 |
| A product the catalog lacks (183) | 136 | | | | 47 |
| Inventory line, name and size (300) | 144 | | 36 | 116 | 4 |
| Inventory line, a size no such product has (293) | 216 | | | | 77 |

Of 80 phrases with two or three products joined by "și", 44 were cut into the right number.

After the December 2026 changes (`AutoAddPolicy`, phrase cutting, decimal commas):

| Phrases | Right | Asked | Guess | Lost | Wrong |
| --- | --- | --- | --- | --- | --- |
| Name and size as written (300) | 177 | 113 | 4 | 6 | 0 |
| The same with misheard letters (300) | 73 | 160 | 4 | 62 | 1 |
| A size no such product has (293) | 291 | | | | 2 |
| A product the catalog lacks (183) | 166 | | | | 17 |
| Inventory line, name and size (300) | 177 | | 4 | 119 | 0 |
| Inventory line, a size no such product has (293) | 291 | | | | 2 |

72 of the 80 joined phrases are cut right, and 207 of their 214 products are found.

- The two wrong sizes are not mistakes: the names have "8 CM" and "5*60" where the phrase has
  "8cm" and "5x60", and the benchmark compares them as text.
- Most of the 17 products the catalog lacks have a sibling with every spoken word, such as
  another length. Nothing in the phrase tells them apart.
- An inventory line counted as lost keeps the spoken words, to be linked by hand.

### Counts said after the product

Phrases made from the 3,172-product catalog of December 2026, with the counts and extra words
people add. "Right" means every count in the phrase was read as said.

| Phrases | Right before | Right after |
| --- | --- | --- |
| One product, then "4 bucăți" (300) | 250 | 284 |
| One product, then "4" (300) | 269 | 282 |
| Two or three products, each then "4 bucăți" (80) | 0 | 62 |
| Two or three products, each then "4" (80) | 0 | 60 |
| Two or three products, the count before each (80) | 62 | 62 |

Lists without counts are cut as before. With one letter wrong in half of the longer words, the
kind of mistake a recognizer makes, 142 of 208 products in lists are still found, against 190
without mistakes: recognition loses more than cutting does.

**Not measured:** whether a list of the catalog's words helps recognition. On Android 13 and
newer the app passes the recognizer the 500 most used words of the product names and aliases
(`EXTRA_BIASING_STRINGS`), which a recognizer may ignore. The emulator's recognizer has no
Romanian pack, and it returned no text for synthesized audio passed as a file, in Romanian or
English. To compare on a phone, say the same twenty products with brand names before and after
installing the build, and write down what the screen shows as heard.

**Tried and not kept:** finding products without the catalog search (FTS). Ranking the whole
catalog instead gave the same accuracy: of the 300 misheard phrases it found one more product and
lost another. For phrases with several products it took 142 ms instead of 52 ms on a desktop JVM.
The 52 ms version ranks only products that share a word with the phrase, and was dropped too: it
no longer finds a product when every word is badly misheard (`ResolveSpokenProductWordIndexTest`).
