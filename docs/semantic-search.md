# Semantic Search

Finds documents by what they mean rather than by the words they contain. Search for `overnight stay in Hamburg` and you can find a hotel invoice that never uses any of those words, including one written in German.

Semantic search is optional and off until an administrator [sets it up](#setting-it-up). [Keyword search](search.md) remains the default and works the same whether or not you use it.

## Keyword or semantic?

Once semantic search is ready, the search page offers a choice of mode next to the search box.

| Use **Keyword** when | Use **Semantic** when |
|---|---|
| You know a word, name or number that is in the document | You can describe the document but don't know its wording |
| You need every match | You want the best few matches |
| You're looking for an invoice number, a code or a surname | You're looking for a topic, or for documents in several languages |

You can combine the two: describe the topic in the semantic search string, and add a [condition](search.md#search-conditions) such as `content like Hamburg` for a word that must appear.

## Searching

Choose **Semantic** and type a phrase or a question, in any [language the model supports](#the-embedding-model). The whole string is read as one description, so:

- every word doesn't have to appear in the document;
- quotes and punctuation have no special meaning, and characters that keyword search rejects are allowed;
- a few descriptive words usually work better than one.

A semantic search needs a search string. Without one there is nothing to compare documents with, and the search is rejected.

### What you get back

Enterfind returns **the 100 closest documents**, closest first. That is different from keyword search in ways worth knowing:

- **There is almost always a result.** Every document is closer or further from your query, and the closest ones are returned even if your collection has nothing on the subject. Read the top results before concluding that you've found something.
- **The total is not a count of matches.** The page says "100 closest documents", and `totalHits` is never more than 100. If filters leave fewer documents than that, you get all of them.
- **Results lean towards the language of your query.** Documents in other languages are found too, but often rank lower. If you know the language of the document, search in it.

Each result shows its **best-matching chunk**: the section of the document's text closest to your query. It's the quickest way to tell a good match from one that is merely the closest available.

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

| Your setup | What to do |
|---|---|
| Installer | Nothing; the PostgreSQL it installs includes pgvector |
| Compose files from this repository | Nothing on a new install. On an older one, change the `postgres` service to the image named in the current Compose file and restart it; your data stays in place |
| Your own or a managed PostgreSQL | Install pgvector on the database server, or enable it with your provider |

Take a [backup](operations.md) before changing the PostgreSQL image. Keep the same PostgreSQL major version, and prefer an image built on the same Linux distribution: moving between Alpine and Debian images changes how text is sorted, and existing text indexes must then be rebuilt with `REINDEX`.

### 2. Enable it

The Settings section shows where you are and what to do next:

| Status | Meaning | Next step |
|---|---|---|
| **Extension not installed** | PostgreSQL doesn't have pgvector | Follow the step above, then **Check again** |
| **Not enabled** | pgvector is installed but not switched on for this database | **Enable** |
| **Administrator needed** | Enterfind's database user isn't allowed to switch it on | Have a database administrator run the statement below, then **Check again** |
| **Downloading model** | The built-in embedding model is being fetched | Wait; progress is shown |
| **Model download failed** | The reason is shown | Fix it, then **Retry** |
| **Provider unavailable** | The AI provider you chose for embeddings isn't answering; the reason is shown | Fix it, then **Retry** |
| **Ready** | Semantic search can be used | Add the Embeddings treatment to a source |

If an administrator is needed, they run this while connected to Enterfind's database:

```sql
CREATE EXTENSION IF NOT EXISTS vector;
```

**Check again** picks up the change without restarting Enterfind.

### 3. Add the Embeddings treatment

Add **Embeddings** to each data source you want to search this way. Existing items are processed as well as new ones. Until the status is **Ready**, adding it is rejected with an explanation.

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

Raising the limit applies to documents processed from then on. It costs processing time, storage and search speed.

### Cost and performance

- **Processing is heavy.** The built-in model runs on the CPU, and the time depends on the amount of text rather than the number of files. On a recent laptop, 1,000 pages of text take about 2 to 3 minutes: a few hundred receipts take a minute or two, while thousands of books take a day or more. A small NAS is considerably slower. It works in the background, and `ConcurrentEmbeddingHandlers` (default 1) limits how much runs at once. On a small NAS, start with the source that matters most. With an [AI provider](#from-your-ai-provider) on a GPU, the same 1,000 pages take about a minute.
- **Search time grows with the collection.** Each search compares your query with every chunk that passes the filters, so results are exact and filters make searches faster. Very large collections can take a few seconds.
- **The first search after a quiet period is slower**, because the model is unloaded from memory when idle.
- **The database grows**, with one vector for every chunk.

### Files it writes

- **The built-in embedding model**, kept in `.enterfind/models` in the home folder of the user running Enterfind (`/home/enterfind/.enterfind/models` in the Docker image). It's downloaded once, during setup, so the server needs outbound access to the model's host at that point and write access to its home folder. Keep the folder on a volume to avoid downloading it again when the container is replaced.
- **ONNX Runtime's native library**, unpacked into the system temp folder when the model first loads. The temp folder must allow running programs: a `tmpfs` mounted with Docker's default `noexec` makes the treatment fail.

The text is read from the database, so documents aren't copied to temporary files.

### Removing it

Removing Embeddings from a data source deletes the vectors for its items. Those items no longer appear in semantic results; keyword search is unaffected. Adding it back processes everything again.

## The embedding model

An embedding model turns text into vectors. One model serves the whole instance, because vectors from different models can't be compared. It can be the built-in model or one from your AI provider.

### Built-in (the default)

Enterfind downloads and runs **Granite Embedding 107M Multilingual**, a small model from IBM, on your server's CPU. It needs no account and no GPU, and its Apache 2.0 license allows commercial use.

It supports English, German, French, Spanish, Italian, Portuguese, Dutch, Czech, Arabic, Chinese, Japanese and Korean. Other languages may work, but expect weaker results.

### From your AI provider

If you have a GPU, a large collection or documents in other languages, you can use the provider configured under **Settings → AI**, the same one the [AI Helper](ai-helper.md) uses. Tick **Use it for: Semantic search** and enter the name of an embedding model; Enterfind fills in its [query prefix](#suggested-models-for-ollama) when it knows the model.

| Provider | Semantic search |
|---|---|
| **Ollama** | Yes. Use it to run a larger model, or to put the work on another machine with a GPU |
| **OpenAI** or a compatible server | Yes. OpenAI charges for the text processed |
| **Anthropic** | Not available; the built-in model is used |
| **None** | The built-in model is used |

Enterfind tests the model before saving the change. After that, semantic search depends on the provider:

- **While it's unavailable**, processing pauses and semantic searches return an error. Documents aren't marked as failed, and keyword search isn't affected.
- **When it reports a rate limit**, Enterfind slows down and retries. A large collection can take a long time on a plan with low limits.
- **Hosted providers charge by the amount of text.** As a guide, 1,000 pages is roughly 750,000 tokens, and each search query a few more. Check your provider's current price per token; the confirmation before a full re-embed shows the number of documents affected.

#### Suggested models for Ollama

| Model name | Strength | License |
|---|---|---|
| `qwen3-embedding:0.6b` | Best on short documents in many languages | Apache 2.0 |
| `snowflake-arctic-embed2` | Best at picking the matching chunk in long documents | Apache 2.0 |
| `bge-m3` | Good all round | MIT |

All three find relevant documents more often than the built-in model, and on a mid-range GPU they process text several times faster than the built-in model does on a CPU.

Some models expect search queries in a particular form. Enterfind fills in **Query prefix** for the models above. For another model, copy the query prefix from the model's description, if it has one. A missing prefix doesn't cause an error, but it can make results worse than the built-in model's.

### Changing the model

Every vector is stored with the identity of the model that made it, and a search uses only vectors from the current model. **Any change of model means every document is processed again**: ticking or unticking the box, choosing another model name, or switching provider while the box is ticked. Enterfind shows how many documents are affected and asks you to confirm.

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
- `score` and `matchedChunk` are null in keyword mode.
- `semanticSearchStatus` reports the setup status and how many documents are ready.

A semantic search on an instance that isn't ready returns an error saying why. It never falls back to keyword search silently.

[AI assistants](ai-access.md) connected to Enterfind can use the same options.

## If something isn't found

1. **Is the document ready?** Check the source's progress, and that Embeddings is enabled on that source.
2. **Does it have text?** A scan needs [OCR](treatment-ocr.md) first.
3. **Is it long?** Check for `embeddings_truncated`.
4. **Are you looking for an exact name or number?** Use keyword search.
5. **Is it in another language?** Try the query in that language, or narrow the filters.

---

**See also:** [Search](search.md) · [Treatments overview](treatments.md) · [Content](treatment-content.md) · [OCR](treatment-ocr.md) · [The API](api.md)

[← Back to documentation index](../README.md)
