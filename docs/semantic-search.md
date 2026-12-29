# Semantic Search

Finds documents by what they mean rather than by the words they contain. Search for `overnight stay in Hamburg` and you can find a hotel invoice that never uses any of those words, including one written in German.

Semantic search is optional and off until an administrator [sets it up](#setting-it-up). [Keyword search](search.md) remains the default and works the same whether or not you use it.

## Keyword or semantic?

Once semantic search is ready, the search page shows a **Semantic** checkbox under the search box. Clear, it is a keyword search; ticked, a semantic one.

| Leave **Semantic** clear when | Tick **Semantic** when |
|---|---|
| You know a word, name or number that is in the document | You can describe the document but don't know its wording |
| You need every match | You want the best few matches |
| You're looking for an invoice number, a code or a surname | You're looking for a topic, or for documents in several languages |

You can combine the two: describe the topic in the semantic search string, and add a [condition](search.md#search-conditions) such as `content like Hamburg` for a word that must appear.

## Searching

Tick **Semantic** and type a phrase or a question, in any [language the model supports](#the-embedding-model). The whole string is read as one description, so:

- every word doesn't have to appear in the document;
- double quotes don't search for an exact phrase. Quotes around the whole string are ignored, and the page reminds you when you use them. For an exact phrase, clear **Semantic**, or add a condition;
- other punctuation has no special meaning either, and characters that keyword search rejects are allowed;
- a few descriptive words usually work better than one.

A semantic search needs a search string. Without one there is nothing to compare documents with: the page asks for a description, and the API rejects the search.

### What you get back

Enterfind returns **the 100 closest documents**, closest first. That is different from keyword search in ways worth knowing:

- **There is almost always a result.** Every document is closer or further from your query, and the closest ones are returned even if your collection has nothing on the subject. Read the top results before concluding that you've found something.
- **The total is not a count of matches.** The page says "100 closest documents", and `totalHits` is never more than 100. If filters leave fewer documents than that, you get all of them.
- **Results lean towards the language of your query.** Documents in other languages are found too, but often rank lower. If you know the language of the document, search in it.

Each result shows its **best-matching chunk**: the section of the document's text closest to your query. It's the quickest way to tell a good match from one that is merely the closest available.

Only its first lines are shown; click them to see all of it. When you open the document, the chunk is highlighted in its text, as the words of a keyword search are.

The chunk shows why the document ranked where it did, not necessarily where your answer is. A document often ranks well because of one section while the part you need is elsewhere in it, so open the document rather than relying on the chunk alone. Larger models from an [AI provider](#from-your-ai-provider) pick the right chunk noticeably more often.

Results also carry a score; use it to compare results within one search, not between searches.

### Sorting

Semantic results are sorted by **relevance**. You can sort by modified date instead, which reorders the same 100 documents and doesn't bring in others.

Keyword search sorts by modified date only.

### Filters

Folder, name and conditions all work as they do in keyword search. **Filters are applied first, and the documents that remain are then ranked**, so you get the 100 closest documents *within* your filters.

### Facets

Facets describe the 100 documents found, and are labelled "Among the 100 closest documents".

Clicking a facet value adds a condition, which ranks again within that value. The new result can therefore hold **more** documents than the facet's count. If `2019/de/hotel` shows 12, that means 12 of the current 100; clicking it searches the whole folder and may return 31.

A value that none of the 100 documents carries isn't listed. You can still filter on it by adding the condition yourself.

### Saved queries

A [saved query](saved-queries.md) remembers its search mode and sort order.

## Setting it up

An administrator does this once for the instance, under **Settings → Semantic search**, and then chooses which data sources to include.

### 1. Make pgvector available

Semantic search stores its data in PostgreSQL using **pgvector**, an extension that lets PostgreSQL store and compare vectors. Semantic search can't run without it. Everything else in Enterfind can.

What you need to do depends on how you run Enterfind. If you don't want semantic search, there is nothing to do: an existing installation keeps working as it is.

**Docker Compose** (the files from this repository, including on [TrueNAS](truenas.md))

| Your installation | What to do |
|---|---|
| New | Nothing; the Compose file runs PostgreSQL 18 with pgvector |
| Existing, on PostgreSQL 16 | [Move to PostgreSQL 18](operations.md#moving-a-compose-installation-to-postgresql-18), or on TrueNAS SCALE follow [its own steps](truenas.md#moving-the-database-to-postgresql-18) |

**Installer**

| Your installation | What to do |
|---|---|
| New | Nothing; it installs PostgreSQL 18 with pgvector |
| Existing, on PostgreSQL 18 | Run `enterfind update --yes`, which adds pgvector |
| Existing, on PostgreSQL 19, Windows | Run `enterfind update --yes`, which adds pgvector |
| Existing, on PostgreSQL 19, Linux or macOS | Not available yet: there is no pgvector build for this combination. `enterfind update` adds it once there is one |

`enterfind status` shows which PostgreSQL version you have.

**Your own or a managed PostgreSQL**

| Your database | What to do |
|---|---|
| pgvector 0.7 or newer is installed or offered by your provider | Nothing here; continue with [Enable it](#2-enable-it). If Enterfind's database user isn't allowed to switch pgvector on, an administrator does it there |
| pgvector isn't installed, or is older than 0.7, and you run the server | Install pgvector 0.7 or newer for your PostgreSQL version on the database server. The package in Ubuntu 24.04 is 0.6; the [PostgreSQL project's own repository](https://www.postgresql.org/download/) has newer ones. If an older version was already switched on, also run `ALTER EXTENSION vector UPDATE;` in Enterfind's database |
| Your provider doesn't offer pgvector | Semantic search can't be used with that database |

### 2. Enable it

The Settings section shows where you are, which embedding model is used, and what to do next:

| Status | Meaning | Next step |
|---|---|---|
| **Extension not installed** | PostgreSQL doesn't have pgvector 0.7 or newer, or can no longer load it; the reason is shown | Follow the step above, then **Check again** |
| **Not enabled** | pgvector is available, but semantic search hasn't been turned on | **Enable** |
| **Administrator needed** | Enterfind's database user isn't allowed to switch it on | Have a database administrator run the statement below, then **Check again** |
| **Downloading model** | The built-in embedding model is being fetched | Wait |
| **Model download failed** | The reason is shown | Fix it, then **Retry** |
| **Built-in model not supported** | This computer can't run the built-in model; [the reason](#the-embedding-model) is shown | Enter an embedding model under **Settings → AI**; see [From your AI provider](#from-your-ai-provider) |
| **Provider unavailable** | The AI provider you chose for embeddings isn't answering, or its address or API key is missing; the reason is shown | Fix it, then **Retry** |
| **Ready** | Semantic search can be used | Add the Embeddings treatment to a source |

If an administrator is needed, they run this while connected to Enterfind's database:

```sql
CREATE EXTENSION IF NOT EXISTS vector;
```

**Check again** picks up the change without restarting Enterfind.

**Enable** also starts the download of the built-in model, about 430 MB. Nothing is downloaded before that, even where pgvector is already set up for you, as it is with the installer. To use Ollama or OpenAI instead, enter an embedding model under **Settings → AI** first; the built-in model is then not downloaded. See [From your AI provider](#from-your-ai-provider).

If the download fails, it isn't retried by itself: choose **Retry**, or restart Enterfind. If the model's files are later lost, for example because a container was replaced, Enterfind downloads them again when it starts.

### 3. Add the Embeddings treatment

Add **Embeddings** to each data source you want to search this way. Existing items are processed as well as new ones, starting with the source's next scan; choose **Scan Now** to start right away. Until the status is **Ready**, it can't be selected, and the source page says why.

The source page shows progress, for example "412 of 737 documents ready". You can search while it runs; a note on the results says how many documents aren't included yet.

## The Embeddings treatment

### What it does

Embeddings takes the text that other treatments extracted, splits it into overlapping sections called **chunks**, and turns each chunk into a vector: a list of numbers that represents its meaning. Chunks with similar meanings get similar vectors.

A search turns your query into a vector in the same way and compares it with the stored ones. A document ranks by its single best chunk, so one relevant page in a long report is enough to find it.

Only document text is used. Filenames, folders and metadata aren't embedded, and neither is what a photo depicts.

### It depends on Content or OCR

Embeddings doesn't read files. It uses the text produced by [Content](treatment-content.md) and [OCR](treatment-ocr.md):

- **Adding it** to a source that has neither also enables Content. OCR is never enabled for you, because it is slow; add it yourself if the source holds scans.
- **It waits** until neither treatment has work left for a document. If one of them fails for good, the text from the other is still used.
- **It runs again** for a document when either treatment produces new text.
- **Removing** Content or OCR re-processes the affected documents with the text that remains. Removing both removes Embeddings too.

A document with no text finishes normally but can't be found by semantic search.

### Fields written

Embeddings writes one [attribute key](item-attributes.md) of its own:

- `embeddings_truncated` — set to `true` only when a document was too long to cover completely (see *Long documents*).

Like every treatment, it also writes `treatmenttype` identifying itself. The vectors are working data and aren't exposed as attributes.

### Long documents

Each document is covered up to a maximum number of chunks, set by `EmbeddingMaxChunksPerDocument`. The default of 200 covers roughly the first 100 pages of an English document. Text after that point isn't considered by semantic search; keyword search still covers it. To list the affected documents, search for the condition `embeddings_truncated equal true`.

Raising the limit applies to documents processed from then on. It costs processing time, storage and search speed. Any treatment is stopped after 10 minutes on one document, so on a slow computer a very high limit makes the longest documents fail.

### Cost and performance

- **Processing is heavy.** The built-in model runs on the CPU, and the time depends on the amount of text rather than the number of files. On a recent laptop, 1,000 pages of text take about 2 to 3 minutes: a few hundred receipts take a minute or two, while thousands of books take a day or more. A small NAS is considerably slower: on a board with a Cortex-A53 processor, the same 1,000 pages take about 40 minutes. It works in the background, and `ConcurrentEmbeddingHandlers` (default 1) limits how much runs at once. On a small NAS, start with the source that matters most. With an [AI provider](#from-your-ai-provider) on a GPU, the same 1,000 pages take about a minute.
- **Search time grows with the collection.** Each search compares your query with every chunk that passes the filters, so results are exact and filters make searches faster. With 12,600 documents, mostly whole books (1.8 million chunks), a search over everything takes about 1 second in the database on 8 CPU cores, and one filtered to a few hundred documents a small fraction of that. It is slower when the vectors don't fit in memory: that collection's take about 5 GB. The [model you choose](#vector-size-check-it-before-you-choose) makes a large difference here.
- **The first search after a quiet period is slower**, because the model is unloaded from memory when idle.
- **The built-in model needs about 1 GB of memory** while it's loaded, on top of what Enterfind and PostgreSQL use. On a device with 2 GB in total it runs, but slowly and with little memory to spare. An [AI provider](#from-your-ai-provider) on another machine is the better choice there.
- **The database grows**, with one vector for every chunk: 1 to 9 KB, depending on the [model's vector size](#vector-size-check-it-before-you-choose).

### Files it writes

- **The built-in embedding model**, kept in `.enterfind/models` in the home folder of the user running Enterfind (`/home/enterfind/.enterfind/models` in the Docker image). It's downloaded once, during setup, so the server needs outbound access to the model's host at that point and write access to its home folder. Keep the home folder on a volume, as the current Compose files do, to avoid downloading it again when the container is replaced.
- **ONNX Runtime's native library**, unpacked into the system temp folder when the model first loads. The temp folder must allow running programs: a `tmpfs` mounted with Docker's default `noexec` makes the treatment fail.
- **The tokenizer's native library**, about 15 MB, unpacked into `.djl.ai` in the same home folder. That folder must allow running programs too.

The text is read from the database, so documents aren't copied to temporary files.

### Removing it

Removing Embeddings from a data source deletes the vectors for its items. Those items no longer appear in semantic results; keyword search is unaffected. This is also how to stop a long run. Adding it back processes everything again.

## The embedding model

An embedding model turns text into vectors. One model serves the whole instance, because vectors from different models can't be compared. It can be the built-in model or one from your AI provider.

**On some computers, only an AI provider can be used,** because a library that the built-in model needs doesn't run there:

- Intel Macs. Macs with Apple silicon can use either.
- Windows for ARM processors.
- Linux with glibc older than 2.34, such as Ubuntu 20.04, Debian 11 and RHEL 8, or without glibc, such as Alpine. `ldd --version` shows the version. This matters only if Enterfind runs directly on such a system: the Docker image brings its own glibc.

Everywhere below, "the built-in model is used" means that on such a computer, semantic search isn't available until you enter an embedding model.

### Built-in (the default)

Enterfind downloads and runs **Granite Embedding 107M Multilingual**, a small model from IBM, on your server's CPU. It needs no account and no GPU, and its Apache 2.0 license allows commercial use.

It supports English, German, French, Spanish, Italian, Portuguese, Dutch, Czech, Arabic, Chinese, Japanese and Korean. Other languages may work, but expect weaker results.

### From your AI provider

If you have a GPU, a large collection or documents in other languages, you can use the provider configured under **Settings → AI**, the same one the [AI Helper](ai-helper.md) uses. The provider has a field for each kind of model, because chat and embedding models are different things:

| Field | Used by | If you leave it empty |
|---|---|---|
| **Chat model** | AI Helper | Ollama: the AI Helper is off. OpenAI and Anthropic: a default model is used |
| **Embedding model** | Semantic search | The built-in model is used |
| **Query prefix** | Semantic search | Queries are sent without a prefix |

You can fill in either model without the other. **Query prefix** appears once you enter an embedding model, and Enterfind fills it in when it [knows the model](#suggested-models-for-ollama).

| Provider | Semantic search |
|---|---|
| **Ollama** | Yes. Use it to run a larger model, or to put the work on another machine with a GPU |
| **OpenAI** or a compatible server | Yes. OpenAI charges for the text processed, and its models have [larger vectors](#vector-size-check-it-before-you-choose) |
| **Anthropic** | Not available, because Anthropic has no embedding models. There is no **Embedding model** field, and the built-in model is used |
| **None** | The built-in model is used |

Enterfind tests the embedding model before saving it, and asks you to confirm because [every document is processed again](#changing-the-model). The confirmation also shows the model's [vector size](#vector-size-check-it-before-you-choose), the database space to expect, and a warning if its vectors are too large for fast searches. **Test Connection** checks the chat model and the embedding model separately and shows a result for each.

From then on, semantic search depends on the provider:

- **While it's unavailable**, processing pauses and semantic searches return an error. Documents aren't marked as failed, and keyword search isn't affected. Enterfind keeps trying, at least once a minute, and carries on when the provider answers; **Retry** tries at once.
- **If its address or API key is removed** while an embedding model is entered, the same happens. Enterfind doesn't switch to the built-in model by itself, because that would process every document again. To go back to the built-in model, clear **Embedding model**.
- **When it reports a rate limit**, Enterfind slows down and retries. A large collection can take a long time on a plan with low limits.
- **Hosted providers charge by the amount of text.** As a guide, 1,000 pages is roughly 750,000 tokens, and each search query a few more. Check your provider's current price per token; the confirmation before a full re-embed shows the number of documents affected.

#### Suggested models for Ollama

| Model name | Strength | License |
|---|---|---|
| `qwen3-embedding:0.6b` | Best on short documents in many languages | Apache 2.0 |
| `snowflake-arctic-embed2` | Best at picking the matching chunk in long documents | Apache 2.0 |
| `bge-m3` | Good all round | MIT |

All three have 1,024 dimensions, a good size for [large collections](#vector-size-check-it-before-you-choose). They find relevant documents more often than the built-in model, and on a mid-range GPU they process text several times faster than the built-in model does on a CPU.

Some models expect search queries in a particular form. Enterfind fills in **Query prefix** for the models above. For another model, copy the query prefix from the model's description, if it has one. A missing prefix doesn't cause an error, but it can make results worse than the built-in model's.

#### Vector size: check it before you choose

Every model turns a chunk of text into a fixed number of values, its *dimensions*. More dimensions means a larger database and slower searches, because each search compares your query with every chunk that passes the filters. It doesn't by itself mean better results. Choose with this in mind, since [changing the model later](#changing-the-model) processes every document again.

| Dimensions | For example | Database size per million chunks | Data to read per search, compared with 1,024 |
|---|---|---|---|
| 384 | The built-in model | 1 GB | A third |
| 768 | | 2 GB | Three quarters |
| 1,024 | The [three suggested for Ollama](#suggested-models-for-ollama) | 3 GB | 1 |
| 1,536 | OpenAI `text-embedding-3-small` | 4 GB | 1.5 times |
| 3,072 | OpenAI `text-embedding-3-large` | 8 GB | 3 times |
| 4,096 | `qwen3-embedding:8b` | 9 GB | 3 times, plus an extra step for every chunk |

With 1,024 dimensions, a search over 1.8 million chunks takes about 1 second in the database on 8 CPU cores.

- **For a large collection, choose a model with 1,024 dimensions or fewer.** The built-in model and all three suggested for Ollama qualify. "Large" means hundreds of thousands of chunks, for example thousands of whole books. For a few thousand ordinary documents, any size is fast enough.
- **Avoid models with more than about 3,900 dimensions.** Their vectors are too large for PostgreSQL to keep together with the rest of the row, so every comparison takes an extra step. Results are still correct, but searches become many times slower.
- **Filters help with every model**, because only the documents that pass them are compared.

Enterfind shows this when you enter a model, before anything changes, so you can enter one to see its size and then cancel. The model's description lists its dimensions too, sometimes as *embedding size* or *embedding length*. Some models exist in several sizes with different dimensions: `qwen3-embedding:0.6b` has 1,024, the larger variants have more.

### Changing the model

Every vector is stored with the identity of the model that made it, and a search uses only vectors from the current model. **Any change of model means every document is processed again**: entering, changing or clearing **Embedding model**, or choosing another provider when that changes which embedding model is used. Enterfind shows how many documents are affected and asks you to confirm; if you cancel, nothing changes.

Each provider keeps its own model names. Changing only the chat model, the address or the API key doesn't process documents again.

Processing runs in the background, and semantic search covers documents as they finish. The same happens if a new Enterfind version changes the built-in model.

Changing only the query prefix takes effect immediately and doesn't process documents again.

## Privacy

With the built-in model, document text and search queries stay on your server, and the only network request is the model download.

With an AI provider, **the text of every document in the sources you've added Embeddings to, and every semantic search query, is sent to that provider**. With Ollama that is a machine you run. With OpenAI the text leaves your network, so Enterfind asks for explicit confirmation first.

The vectors are derived from your documents, and the matching chunks are taken from their text. Both are part of a database dump, so protect dumps as you would the documents.

## Backups

Vectors are included in a normal database backup. To restore one, the target PostgreSQL must have pgvector installed; without it, the restore reports errors for the vector table.

## Using it from the API

`search` accepts a mode and a sort field alongside its usual arguments:

```graphql
query {
  search(
    searchString: "overnight stay in Hamburg"
    searchMode: SEMANTIC
    sortBy: RELEVANCE
    folder: "2019"
    howmany: 10
  ) {
    totalHits
    items {
      name
      folder
      score
      matchedChunk
    }
  }
}
```

- `searchMode` is `KEYWORD` (the default) or `SEMANTIC`. `getFacets` and `availableItemAttributeKeys` accept it too; pass the same value to all three so that they describe the same documents.
- `sortBy` is `RELEVANCE` or `MODIFIED`. It defaults to `RELEVANCE` for semantic search and `MODIFIED` for keyword search, which doesn't support `RELEVANCE`. `sortDirection` applies only to `MODIFIED`.
- `score` and `matchedChunk` are null in keyword mode. `matchedChunk` is also null for a document whose text has just changed.
- `semanticSearchStatus` reports the setup status. Administrators can also call `enableSemanticSearch` and `checkSemanticSearch`, which do the same as **Enable** and **Check again**. To retry a failed download, call `enableSemanticSearch` again.
- `pendingDocuments(searchMode: SEMANTIC)` is the number of documents that aren't included yet because they are still being processed.
- `dataSourceStats` has the progress of one source, in `semanticSearchDocuments { done pending }`. It is null for a source without Embeddings.
- `createSavedQuery` accepts `searchMode` and `sortBy` as well.
- `changeEmbeddingModel` chooses the AI provider, its embedding model and the query prefix (administrators only). Without `confirmed: true`, a change of model is only tested and reported, with the number of documents it affects. `setAiSetting` refuses changes that would replace the model.
- `aiCapabilities` says what the AI settings allow, and `testAiProvider` does the same as **Test Connection**.

A semantic search on an instance that isn't ready returns an error saying why. It never falls back to keyword search silently.

The result of a semantic search is kept for a minute, so that paging and facets describe the same documents. Until then, the same search can miss a document that has only just been processed.

[AI assistants](ai-access.md) connected to Enterfind can use the same options.

## Setup problems

| Problem | Cause and fix |
|---|---|
| **The status stays at Extension not installed** | pgvector is missing on the database server, is older than 0.7, or was installed for a different PostgreSQL version. With the installer, run `enterfind update --yes`; on PostgreSQL 19 on Linux or macOS there is no build yet |
| **The installer warns that it couldn't add pgvector** | The download failed or didn't match its expected checksum. Everything else is installed and works. Run `enterfind update --yes` to try again |
| **The status went back to Extension not installed** | PostgreSQL was updated or its image changed, and the new one lacks pgvector. The stored vectors are still there. Install pgvector for that PostgreSQL version, then **Check again** |
| **The status stays at Administrator needed** | The statement was run in another database. Connect to Enterfind's own database, run it there, then **Check again** |
| **Embeddings was added but nothing is processed** | Existing items are picked up by the source's next scan. Choose **Scan Now** |

## If something isn't found

1. **Is the document ready?** Check the source's progress, and that Embeddings is enabled on that source.
2. **Does it have text?** A scan needs [OCR](treatment-ocr.md) first.
3. **Is it long?** Check for `embeddings_truncated`.
4. **Are you looking for an exact name or number?** Use keyword search.
5. **Did its processing fail?** Documents that failed too often are left out of the source's progress, so it can say that all are ready while some are missing. [Operations](operations.md#the-two-counts-that-mean-read-the-log) shows how to list them.
6. **Is it in another language?** Try the query in that language, or narrow the filters.

---

**See also:** [Search](search.md) · [Treatments overview](treatments.md) · [Content](treatment-content.md) · [OCR](treatment-ocr.md) · [The API](api.md)

[← Back to documentation index](../README.md)
