package dev.svod.engine.index

import kotlinx.coroutines.runBlocking
import org.apache.lucene.analysis.standard.StandardAnalyzer
import org.apache.lucene.document.Document
import org.apache.lucene.document.Field
import org.apache.lucene.document.KnnFloatVectorField
import org.apache.lucene.document.StoredField
import org.apache.lucene.document.StringField
import org.apache.lucene.document.TextField
import org.apache.lucene.index.DirectoryReader
import org.apache.lucene.index.IndexWriter
import org.apache.lucene.index.IndexWriterConfig
import org.apache.lucene.index.VectorSimilarityFunction
import org.apache.lucene.store.FSDirectory
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An index built before the CJK analyzer is rewritten once, keyword-only, reusing every stored vector. */
class IndexAnalyzerUpgradeTest {

    /**
     * Rebuild every document of the index at [dir] with StandardAnalyzer, the analyzer used before
     * analyzerVersion 2, keeping the stored fields and vectors. This is what an existing vault holds.
     */
    private fun rewriteAsLegacy(dir: Path) {
        FSDirectory.open(dir).use { d ->
            val docs = DirectoryReader.open(d).use { r ->
                val sf = r.storedFields()
                (0 until r.maxDoc()).map { sf.document(it) }
            }
            val cfg = IndexWriterConfig(StandardAnalyzer()).setOpenMode(IndexWriterConfig.OpenMode.CREATE)
            IndexWriter(d, cfg).use { w ->
                for (old in docs) {
                    val n = Document()
                    for (f in listOf("chunkId", "path", "blob", "contentHash")) n.add(StringField(f, old.get(f), Field.Store.YES))
                    n.add(TextField("heading", old.get("heading"), Field.Store.YES))
                    n.add(TextField("text", old.get("text"), Field.Store.YES))
                    n.add(StoredField("ord", old.getField("ord").numericValue().toInt()))
                    old.getBinaryValue(LuceneIndex.VEC_BYTES_FIELD)?.let { bytes ->
                        n.add(KnnFloatVectorField(LuceneIndex.VEC_FIELD, LuceneIndex.bytesToFloats(bytes), VectorSimilarityFunction.COSINE))
                        n.add(StoredField(LuceneIndex.VEC_BYTES_FIELD, bytes))
                    }
                    w.addDocument(n)
                }
                w.commit()
            }
        }
    }

    @Test
    fun `an index from the old analyzer is rewritten keyword-only on boot`() = runBlocking {
        IndexFixture.create().use { fx ->
            fx.seed("a.md", "# 城市\n我住在北京")
            fx.seed("b.md", "# 戏曲\n京剧在北方很流行")
            fx.seed("c.md", "# Garden\nphotosynthesis converts light to energy")

            val first = FakeEmbedder("m")
            val docs: Int
            fx.newIndex(first).use { idx -> docs = idx.docCount() }
            assertTrue(first.passageCalls.get() >= 3)

            rewriteAsLegacy(fx.indexDir)
            val metaFile = fx.indexDir.resolve("meta.json")
            IndexMeta.save(metaFile, IndexMeta.load(metaFile)!!.copy(analyzerVersion = 1))

            val second = FakeEmbedder("m")
            fx.newIndex(second).use { idx ->
                assertEquals(0, second.passageCalls.get(), "the analyzer rewrite must reuse every stored vector")
                assertEquals(docs, idx.docCount())
                val hits = idx.search(SearchQuery("北京", mode = SearchMode.KEYWORD, limit = 50)).hits.map { it.path }.toSet()
                assertEquals(setOf("a.md"), hits)
                val en = idx.search(SearchQuery("photosynthesis", mode = SearchMode.KEYWORD, limit = 50)).hits.map { it.path }.toSet()
                assertEquals(setOf("c.md"), en)
                assertTrue(idx.search(SearchQuery("photosynthesis", mode = SearchMode.SEMANTIC)).hits.isNotEmpty())
                assertEquals(fx.engine.head(), idx.headCommitIndexed())
            }
            val meta = IndexMeta.load(metaFile)!!
            assertEquals(IndexMeta.ANALYZER_VERSION, meta.analyzerVersion)
            assertEquals(IndexMeta.SCHEMA_VERSION, meta.schemaVersion)

            // A third boot has nothing left to rewrite or embed.
            val third = FakeEmbedder("m")
            fx.newIndex(third).use { idx ->
                assertEquals(0, third.passageCalls.get())
                assertEquals(setOf("a.md"), idx.search(SearchQuery("北京", mode = SearchMode.KEYWORD)).hits.map { it.path }.toSet())
            }
        }
    }

    @Test
    fun `a fresh index records the current analyzer version`() = runBlocking {
        IndexFixture.create().use { fx ->
            fx.seed("a.md", "# 城市\n我住在北京")
            fx.newIndex(FakeEmbedder("m")).use { }
            assertEquals(IndexMeta.ANALYZER_VERSION, IndexMeta.load(fx.indexDir.resolve("meta.json"))!!.analyzerVersion)
        }
    }
}
