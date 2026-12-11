package com.ykb.review.config

import com.ykb.review.bitbucket.PullRequestRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

class SharedInstructionsTest {

    private val rulesRepo = SharedRulesRepo("SDLC", "ai-review-rules", "")

    private class FakeLoader(var files: Map<String, String>) {
        val requested = mutableListOf<String>()
        var fail = false
        fun load(repo: SharedRulesRepo, path: String): String? {
            requested += "${repo.projectKey}/${repo.slug}@${repo.ref}:$path"
            if (fail) throw IOException("ağ hatası")
            return files[path]
        }
    }

    @Test
    fun `VS Code duzeni genelden ozele okunur, olmayanlar atlanir`() {
        val loader = FakeLoader(
            mapOf(
                "general.md" to "G",
                "projects/PAY/general.md" to "P",
                "projects/PAY/repos/payment-api.md" to "R",
                "projects/CRM/general.md" to "C",
            ),
        )

        val result = SharedInstructions(loader::load).layers(rulesRepo, "PAY", "payment-api")

        assertEquals(
            listOf("general.md", "projects/PAY/general.md", "projects/PAY/repos/payment-api.md"),
            result.layers.map { it.source },
        )
        assertEquals(listOf("G", "P", "R"), result.layers.map { it.text })
        assertEquals("Ortak talimatlar · PAY projesi", result.layers[1].title)
        assertTrue(result.failed.isEmpty())
        // Dal boşsa varsayılan dal okunur: `at` gönderilmez.
        assertEquals("SDLC/ai-review-rules@:general.md", loader.requested.first())
    }

    @Test
    fun `eski IntelliJ duzeni ve kucuk harfli klasorler de okunur, VS Code duzeni onceliklidir`() {
        val intellij = FakeLoader(mapOf("projects/PAY.md" to "eski proje", "repos/pay/payment-api.md" to "eski repo"))
        val fromIntellij = SharedInstructions(intellij::load).layers(rulesRepo, "PAY", "Payment-API")
        assertEquals(listOf("projects/PAY.md", "repos/pay/payment-api.md"), fromIntellij.layers.map { it.source })
        assertTrue(intellij.requested.indexOf("SDLC/ai-review-rules@:projects/PAY/repos/Payment-API.md") <
            intellij.requested.indexOf("SDLC/ai-review-rules@:repos/pay/payment-api.md"))

        val both = FakeLoader(mapOf("projects/PAY.md" to "eski", "projects/PAY/general.md" to "yeni"))
        assertEquals(listOf("projects/PAY/general.md"), SharedInstructions(both::load).layers(rulesRepo, "PAY", null).layers.map { it.source })
    }

    @Test
    fun `proje bilinmiyorsa yalnizca genel dosya okunur`() {
        val loader = FakeLoader(mapOf("general.md" to "G"))

        val result = SharedInstructions(loader::load).layers(rulesRepo, null, null)

        assertEquals(listOf("general.md"), result.layers.map { it.source })
        assertEquals(1, loader.requested.size)
    }

    @Test
    fun `TTL icinde ikinci okuma aga gitmez, sure dolunca yeniden okunur`() {
        var now = 0L
        val loader = FakeLoader(mapOf("general.md" to "G1"))
        val shared = SharedInstructions(loader::load, ttlMs = 1000, now = { now })

        shared.layers(rulesRepo, null, null)
        loader.files = mapOf("general.md" to "G2")
        now = 500
        assertEquals("G1", shared.layers(rulesRepo, null, null).layers.single().text)
        assertEquals(1, loader.requested.size)

        now = 1500
        assertEquals("G2", shared.layers(rulesRepo, null, null).layers.single().text)
    }

    @Test
    fun `okuma hatasinda son basarili icerik kullanilir`() {
        var now = 0L
        val loader = FakeLoader(mapOf("general.md" to "G"))
        val shared = SharedInstructions(loader::load, ttlMs = 1000, now = { now })
        shared.layers(rulesRepo, null, null)

        loader.fail = true
        now = 5000

        assertEquals("G", shared.layers(rulesRepo, null, null).layers.single().text)
    }

    @Test
    fun `hic onbellek yokken okuma hatasi incelemeyi dusurmez ve raporlanir`() {
        val loader = FakeLoader(emptyMap()).apply { fail = true }

        val result = SharedInstructions(loader::load).layers(rulesRepo, "PAY", "api")

        assertTrue(result.layers.isEmpty())
        assertEquals(listOf("general.md", "projects/PAY/general.md", "projects/PAY/repos/api.md"), result.failed)
    }

    @Test
    fun `toplam sinir asilinca once en genel katmanlar cikarilir`() {
        val layers = listOf(
            InstructionLayer("Ortak talimatlar · Genel", "general.md", "g".repeat(InstructionResolver.MAX_INSTRUCTION_CHARS)),
            InstructionLayer("Ortak talimatlar · api reposu", "projects/PAY/repos/api.md", "Repo kuralı"),
        )

        val resolved = InstructionResolver.fitToLimit(layers)

        assertTrue(resolved.truncated)
        assertEquals(listOf("projects/PAY/repos/api.md"), resolved.sources)
        assertEquals("## Ortak talimatlar · api reposu\nRepo kuralı", resolved.text)
        assertFalse(InstructionResolver.fitToLimit(layers.drop(1)).truncated)
    }

    @Test
    fun `repo ayari PROJE-slug bicimini zorunlu kilar ve dal bos kalabilir`() {
        assertEquals(SharedRulesRepo("SDLC", "rules", ""), SharedRulesRepo.parse(" SDLC/rules ", ""))
        assertEquals("develop", SharedRulesRepo.parse("SDLC/rules", "develop")?.branch)
        assertEquals("refs/heads/develop", SharedRulesRepo.parse("SDLC/rules", " develop ")?.ref)
        assertEquals("", SharedRulesRepo.parse("SDLC/rules", "")?.ref)
        assertNull(SharedRulesRepo.parse("", "master"))
        assertNull(SharedRulesRepo.parse("rules", "master"))
        assertNull(SharedRulesRepo.parse("a/b/c", "master"))
    }

    @Test
    fun `repo ayari Bitbucket repo adresini ve kisisel repoyu kabul eder`() {
        assertEquals(
            SharedRulesRepo("SDLC", "rules", ""),
            SharedRulesRepo.parse("https://git.test/bitbucket/projects/SDLC/repos/rules/browse", ""),
        )
        // Kişisel repo REST API'de ~kullanıcı projesidir.
        assertEquals(
            SharedRulesRepo("~t0101505", "ai-review-rules", ""),
            SharedRulesRepo.parse("https://git.test/bitbucket/users/t0101505/repos/ai-review-rules/browse", ""),
        )
        assertNull(SharedRulesRepo.parse("https://git.test/bitbucket/users/t0101505", "master"))
    }

    @Test
    fun `ortak repo yokken yalnizca IDE talimatlari VS Code basliklariyla kullanilir`() {
        val settings = ReviewSettingsState().apply {
            extraInstructions = "genel kural"
            repoInstructions = mutableMapOf("host/pay/api" to "repo kuralı")
        }
        val resolver = InstructionResolver(settings, SharedInstructions({ _, _ -> error("çağrılmamalı") }))

        val resolved = resolver.forPullRequest(PullRequestRef("https://host", "PAY", "api", 1))

        assertEquals("## Kişisel ayarlar · Genel\ngenel kural\n\n## Kişisel ayarlar · Repo\nrepo kuralı", resolved.text)
        assertEquals("IDE genel + IDE repo", resolved.summary)
    }

    @Test
    fun `ortak ve IDE katmanlari genelden ozele basliklarla birlestirilir`() {
        val settings = ReviewSettingsState().apply {
            sharedRulesRepo = "SDLC/ai-review-rules"
            extraInstructions = "ide genel"
            repoInstructions = mutableMapOf("host/pay/api" to "ide repo")
        }
        val loader = FakeLoader(
            mapOf("general.md" to "ortak genel", "projects/PAY/general.md" to "ortak proje", "projects/PAY/repos/api.md" to "ortak repo"),
        )
        val resolver = InstructionResolver(settings, SharedInstructions(loader::load))

        val resolved = resolver.forPullRequest(PullRequestRef("https://host", "PAY", "api", 1))

        assertEquals(
            """
            ## Ortak talimatlar · Genel
            ortak genel

            ## Ortak talimatlar · PAY projesi
            ortak proje

            ## Ortak talimatlar · api reposu
            ortak repo

            ## Kişisel ayarlar · Genel
            ide genel

            ## Kişisel ayarlar · Repo
            ide repo
            """.trimIndent(),
            resolved.text,
        )
        assertEquals("general.md + projects/PAY/general.md + projects/PAY/repos/api.md + IDE genel + IDE repo", resolved.summary)
    }

    @Test
    fun `remote URL'lerinden proje ve repo cikarilir`() {
        val base = "https://sdlc.example.com/bitbucket"
        fun id(vararg urls: String) = InstructionResolver.repoIdentityForRemotes(urls.toList(), base)

        assertEquals("PAY" to "payment-api", id("https://sdlc.example.com/bitbucket/scm/pay/payment-api.git"))
        assertEquals("PAY" to "payment-api", id("ssh://git@sdlc.example.com:7999/pay/payment-api.git"))
        assertEquals("PAY" to "payment-api", id("git@sdlc.example.com:pay/payment-api.git"))
        assertEquals(
            "PAY" to "payment-api",
            id("https://github.com/someone/fork.git", "https://sdlc.example.com/bitbucket/scm/pay/payment-api.git"),
        )
        assertNull(id("https://sdlc.example.com/bitbucket/scm/~user/kisisel.git"))
        assertNull(id())
    }
}
