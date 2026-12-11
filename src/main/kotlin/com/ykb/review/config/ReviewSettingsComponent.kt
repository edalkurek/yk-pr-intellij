package com.ykb.review.config

import com.intellij.icons.AllIcons
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.ykb.review.ai.ChatMessage
import com.ykb.review.ai.LLMClient
import com.ykb.review.bitbucket.BitbucketClient
import com.ykb.review.bitbucket.BitbucketRepository
import com.ykb.review.net.Http
import com.ykb.review.util.safeMessage
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.plaf.basic.BasicComboBoxRenderer
import javax.swing.table.DefaultTableModel

/**
 * Ayarlar formu. Gizli bilgiler (token / API key) yalnızca kullanıcı yeni değer yazarsa kaydedilir;
 * mevcut değer alanlarda gösterilmez, "Kayıtlı" ipucu ile belirtilir.
 */
class ReviewSettingsComponent {
    lateinit var mainPanel: JPanel
        private set

    val bitbucketUrlField = JBTextField()
    val bitbucketTokenField = JBPasswordField()

    val autoReviewEnabledCheck = JBCheckBox("Auto PR Review'u etkinleştir")
    val autoReviewIntervalSpinner = JSpinner(SpinnerNumberModel(5, 1, 1440, 1))
    val includeOwnPullRequestsCheck = JBCheckBox("Kendi PR'larımı da incele")

    val aiBaseUrlField = JBTextField()
    val aiApiKeyField = JBPasswordField()
    val modelCombo = ComboBox(DefaultComboBoxModel(ReviewSettingsState.PRESET_MODELS.toTypedArray())).apply { isEditable = true }
    private val addModelBtn = JButton("Model Ekle", AllIcons.General.Add).apply {
        toolTipText = "Listeye yeni model adı ekler (ör. openai/gpt-4.1)"
    }
    private val removeModelBtn = JButton("Modeli Kaldır", AllIcons.General.Remove).apply {
        toolTipText = "Seçili, sonradan eklenmiş modeli listeden kaldırır (hazır modeller kaldırılamaz)"
    }

    val extraInstructionsArea = JBTextArea(4, 40)

    // İnceleme kalitesi (VS Code review.* ayarlarıyla aynı)
    val minConfidenceCombo = ComboBox(arrayOf("low", "medium", "high")).apply {
        renderer = object : BasicComboBoxRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
                val text = when (value) {
                    "low" -> "Düşük — tahmine dayalı bulgular dahil hepsi"
                    "high" -> "Yüksek — yalnızca diff'te doğrudan kanıtlananlar"
                    else -> "Orta — tahmine dayalı bulguları ele"
                }
                return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
            }
        }
    }
    val contextLinesSpinner = JSpinner(SpinnerNumberModel(20, 0, 200, 5))
    val enclosingContextCheck = JBCheckBox("Değişikliği içeren fonksiyon/metodun tamamını bağlam olarak gönder (en fazla 150 satır)")
    val verificationEnabledCheck = JBCheckBox("Bulguları ikinci bir model çağrısıyla doğrula (0–10 puan)")
    val verificationMinScoreSpinner = JSpinner(SpinnerNumberModel(5, 0, 10, 1))
    val incrementalReviewCheck = JBCheckBox("Artımlı inceleme: PR daha önce incelendiyse yalnızca sonraki değişiklikleri incele")

    // Arayüz tercihleri
    val publicationModeCombo = ComboBox(
        arrayOf(ReviewSettingsState.PUBLICATION_ASK, ReviewSettingsState.PUBLICATION_IDE, ReviewSettingsState.PUBLICATION_PUBLISH),
    ).apply {
        renderer = object : BasicComboBoxRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
                val text = when (value) {
                    ReviewSettingsState.PUBLICATION_IDE -> "Yalnızca IDE'de göster"
                    ReviewSettingsState.PUBLICATION_PUBLISH -> "Doğrudan Bitbucket'a yorum yaz"
                    else -> "Her seferinde sor"
                }
                return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
            }
        }
    }
    val openDiffAfterReviewCheck = JBCheckBox("PR incelemesi bitince değişiklikleri diff görüntüleyicide otomatik aç")
    val showInlaysCheck = JBCheckBox("Editör ve diff'te bulgu satırlarının sonunda kısa açıklama göster")

    val repoInstructionsModel = object : DefaultTableModel(arrayOf("Repo", "Özel Talimat"), 0) {
        override fun isCellEditable(row: Int, column: Int): Boolean = column == 1
    }
    val repoInstructionsTable = JBTable(repoInstructionsModel)

    val sharedRulesRepoField = JBTextField().apply { emptyText.text = "PROJE/repo-slug veya Bitbucket repo adresi" }
    val sharedRulesBranchField = JBTextField().apply { emptyText.text = "varsayılan dal" }
    private val testSharedRulesBtn = JButton("Test Et / Yenile")
    private val sharedRulesTestResult = JBLabel()

    private val testBitbucketBtn = JButton("Bitbucket Bağlantısını Test Et")
    private val testModelBtn = JButton("Model Bağlantısını Test Et")
    private val bitbucketTestResult = JBLabel()
    private val modelTestResult = JBLabel()
    private val clearCredentialsBtn = JButton("Kayıtlı Kimlik Bilgilerini Sil")
    private val fetchReposBtn = JButton("Yetkili Repolarımı Çek", AllIcons.Actions.Download).apply {
        toolTipText = "Bitbucket'ta erişiminiz olan repolardan seçin"
        addActionListener { fetchRepositories() }
    }

    init {
        extraInstructionsArea.lineWrap = true
        extraInstructionsArea.wrapStyleWord = true
        repoInstructionsTable.emptyText.text = "Henüz repo kuralı yok. + ile ekleyin veya yetkili repolarınızı çekin."

        testBitbucketBtn.addActionListener { testBitbucket() }
        testModelBtn.addActionListener { testModel() }
        addModelBtn.addActionListener { addModel() }
        removeModelBtn.addActionListener { removeSelectedModel() }
        modelCombo.addActionListener { updateModelButtons() }
        testSharedRulesBtn.addActionListener { testSharedRules() }
        clearCredentialsBtn.addActionListener { clearCredentials() }
        verificationEnabledCheck.addActionListener { verificationMinScoreSpinner.isEnabled = verificationEnabledCheck.isSelected }
        contextLinesSpinner.addChangeListener { enclosingContextCheck.isEnabled = (contextLinesSpinner.value as Number).toInt() > 0 }

        val repoTablePanel = ToolbarDecorator.createDecorator(repoInstructionsTable)
            .setAddAction {
                val key = Messages.showInputDialog(
                    mainPanel,
                    "Repo anahtarı (ör. sdlc.yapikredi.com.tr/PROJ/repo-slug):",
                    "Repo Kuralı",
                    Messages.getQuestionIcon(),
                )
                if (!key.isNullOrBlank()) promptForRepoInstruction(key.trim().lowercase())
            }
            .setEditAction {
                val row = repoInstructionsTable.selectedRow
                if (row >= 0) {
                    val key = repoInstructionsModel.getValueAt(repoInstructionsTable.convertRowIndexToModel(row), 0)?.toString().orEmpty()
                    if (key.isNotBlank()) promptForRepoInstruction(key)
                }
            }
            .setRemoveAction {
                val row = repoInstructionsTable.selectedRow
                if (row >= 0) repoInstructionsModel.removeRow(repoInstructionsTable.convertRowIndexToModel(row))
            }
            .setPreferredSize(Dimension(JBUI.scale(500), JBUI.scale(160)))
            .createPanel()

        val repoSectionPanel = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(JBLabel("<html><b>Repo Bazlı Özel İnceleme Talimatları</b></html>"), BorderLayout.NORTH)
            add(repoTablePanel, BorderLayout.CENTER)
            // AnActionButton yeni IDE sürümlerinde kullanımdan kalktığı için araç çubuğu yerine düz buton.
            add(JPanel(BorderLayout(0, JBUI.scale(2))).apply {
                add(row(fetchReposBtn), BorderLayout.NORTH)
                add(comment("Bir repo PR'ı veya yerel deposu incelenirken genel kurallara ek olarak kullanılır. Ortak talimat reposundaki kurallar bunlardan önce uygulanır. Çift tıklayarak düzenleyin."), BorderLayout.SOUTH)
            }, BorderLayout.SOUTH)
        }

        mainPanel = FormBuilder.createFormBuilder()
            .addComponent(JBLabel("<html><b>Bitbucket Bağlantısı</b></html>"))
            .addLabeledComponent("Bitbucket URL:", bitbucketUrlField, 1, false)
            .addLabeledComponent("Access Token:", bitbucketTokenField, 1, false)
            .addComponentToRightColumn(comment("Bitbucket → Profil → HTTP access tokens. IDE'nin güvenli deposunda saklanır."))
            .addComponent(row(testBitbucketBtn, clearCredentialsBtn, bitbucketTestResult))

            .addSeparator()
            .addComponent(JBLabel("<html><b>AI Model ve Servis Ayarları</b></html>"))
            .addLabeledComponent("AI API Base URL:", aiBaseUrlField, 1, false)
            .addLabeledComponent("API Key:", aiApiKeyField, 1, false)
            .addLabeledComponent("Model:", modelCombo, 1, false)
            .addComponentToRightColumn(row(addModelBtn, removeModelBtn))
            .addComponentToRightColumn(comment("Listede olmayan bir modeli \"Model Ekle\" ile ekleyin; eklenen modeller kaydedilir ve tekrar seçilebilir."))
            .addComponent(row(testModelBtn, modelTestResult))

            .addSeparator()
            .addComponent(JBLabel("<html><b>Auto PR Review</b></html>"))
            .addComponent(autoReviewEnabledCheck)
            .addLabeledComponent("Tarama sıklığı:", row(autoReviewIntervalSpinner, JBLabel("dakika")), 1, false)
            .addComponent(includeOwnPullRequestsCheck)

            .addSeparator()
            .addComponent(JBLabel("<html><b>Arayüz</b></html>"))
            .addLabeledComponent("İnceleme sonucu:", publicationModeCombo, 1, false)
            .addComponent(openDiffAfterReviewCheck)
            .addComponent(showInlaysCheck)

            .addSeparator()
            .addComponent(JBLabel("<html><b>İnceleme</b></html>"))
            .addLabeledComponent("Genel özel inceleme kuralları:", JBScrollPane(extraInstructionsArea), 1, true)

            .addSeparator()
            .addComponent(JBLabel("<html><b>İnceleme Kalitesi</b></html>"))
            .addLabeledComponent("En düşük model güveni:", minConfidenceCombo, 1, false)
            .addLabeledComponent("Bağlam satırı:", row(contextLinesSpinner, JBLabel("satır (değişikliğin üstü ve altı; 0 = kapalı)")), 1, false)
            .addComponent(enclosingContextCheck)
            .addComponent(verificationEnabledCheck)
            .addLabeledComponent("Yayın için en düşük doğrulama puanı:", verificationMinScoreSpinner, 1, false)
            .addComponentToRightColumn(comment("0 puan alanlar atılır; eşiğin altındakiler panelde \"düşük güven\" olarak yayın dışı görünür."))
            .addComponent(incrementalReviewCheck)
            .addComponentToRightColumn(comment("Önceki incelenen commit bulunamazsa (ör. force push) tam inceleme yapılır."))

            .addSeparator()
            .addComponent(JBLabel("<html><b>Ortak Talimat Reposu</b></html>"))
            .addLabeledComponent("Repo:", sharedRulesRepoField, 1, false)
            .addLabeledComponent("Dal:", sharedRulesBranchField, 1, false)
            .addComponentToRightColumn(comment("Düzen: general.md, projects/PROJE/general.md, projects/PROJE/repos/repo.md. Dal boşsa varsayılan dal."))
            .addComponent(row(testSharedRulesBtn, sharedRulesTestResult))

            .addSeparator()
            .addComponent(repoSectionPanel)
            .addComponentFillVertically(JPanel(), 0)
            .panel
    }

    /** Ayarlar yüklendikten sonra (reset) bağımlı görünümleri eşitler. */
    fun syncDependentState() {
        verificationMinScoreSpinner.isEnabled = verificationEnabledCheck.isSelected
        enclosingContextCheck.isEnabled = (contextLinesSpinner.value as Number).toInt() > 0
        bitbucketTestResult.text = ""
        bitbucketTestResult.icon = null
        modelTestResult.text = ""
        modelTestResult.icon = null
        sharedRulesTestResult.text = ""
        sharedRulesTestResult.icon = null
    }

    private fun comment(text: String): JBLabel = JBLabel(text).apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    private fun showResult(label: JBLabel, ok: Boolean, text: String) {
        label.icon = if (ok) AllIcons.General.InspectionsOK else AllIcons.General.Error
        label.text = text
        label.toolTipText = text
        label.foreground = if (ok) UIUtil.getLabelForeground() else JBColor.namedColor("Label.errorForeground", JBColor.RED)
    }

    // ------------------------------------------------------------------ getters

    /** Hazır modeller dışında listede bulunan (kullanıcının eklediği) modeller. */
    val customModels: List<String>
        get() {
            val list = (0 until modelCombo.itemCount).map { modelCombo.getItemAt(it).toString() }
            return list.filterNot { ReviewSettingsState.isPresetModel(it) }
        }

    /** Model listesini hazır + özel modellerle doldurur ve [selected] modeli seçer (listede yoksa eklenir). */
    fun setModels(custom: List<String>, selected: String) {
        val all = ReviewSettingsState.mergeModels(custom + listOfNotNull(selected.trim().takeIf { it.isNotEmpty() }))
        modelCombo.model = DefaultComboBoxModel(all.toTypedArray())
        modelCombo.selectedItem = all.firstOrNull { it.equals(selected.trim(), ignoreCase = true) } ?: all.first()
        updateModelButtons()
    }

    val model: String get() = (modelCombo.editor.item ?: modelCombo.selectedItem)?.toString()?.trim().orEmpty()
    val interval: Int get() = (autoReviewIntervalSpinner.value as Number).toInt()
    val contextLines: Int get() = (contextLinesSpinner.value as Number).toInt()
    val verificationMinScore: Int get() = (verificationMinScoreSpinner.value as Number).toInt()
    val typedBitbucketToken: String get() = String(bitbucketTokenField.password).trim()
    val typedApiKey: String get() = String(aiApiKeyField.password).trim()

    fun repoInstructions(): Map<String, String> {
        if (repoInstructionsTable.isEditing) repoInstructionsTable.cellEditor?.stopCellEditing()
        val result = LinkedHashMap<String, String>()
        for (i in 0 until repoInstructionsModel.rowCount) {
            val key = repoInstructionsModel.getValueAt(i, 0)?.toString()?.trim().orEmpty()
            val value = repoInstructionsModel.getValueAt(i, 1)?.toString()?.trim().orEmpty()
            if (key.isNotEmpty() && value.isNotEmpty()) result[key] = value
        }
        return result
    }

    fun setRepoInstructions(map: Map<String, String>) {
        repoInstructionsModel.rowCount = 0
        map.toSortedMap().forEach { (k, v) -> repoInstructionsModel.addRow(arrayOf<Any>(k, v)) }
    }

    fun updateSecretHints(settings: ReviewSettingsState) {
        bitbucketTokenField.text = ""
        aiApiKeyField.text = ""
        bitbucketTokenField.emptyText.text = if (settings.bitbucketTokenStored || settings.bitbucketToken.isNotBlank()) "Kayıtlı" else "Bitbucket HTTP access token"
        aiApiKeyField.emptyText.text = if (settings.modelApiKeyStored || settings.aiApiKey.isNotBlank()) "Kayıtlı" else "Gerekmiyorsa boş bırakın"
    }

    // ------------------------------------------------------------------ actions

    /** Yazılan token varsa onu, yoksa kayıtlı olanı kullanır. */
    private fun bitbucketClient(): BitbucketClient {
        val token = typedBitbucketToken.ifEmpty { SecretStore.get(SecretStore.Key.BITBUCKET_TOKEN).orEmpty() }
        return BitbucketClient(
            bitbucketUrlField.text.trim(),
            token,
            Http.client(30, 60, 30, false),
        )
    }

    private fun <T> withProgress(title: String, block: () -> T): Result<T> {
        var result: Result<T> = Result.failure(IllegalStateException("İşlem tamamlanmadı"))
        val finished = ProgressManager.getInstance().runProcessWithProgressSynchronously(
            { result = runCatching(block) },
            title,
            true,
            null,
            mainPanel,
        )
        return if (finished) result else Result.failure(IllegalStateException("İşlem iptal edildi."))
    }

    private fun testBitbucket() {
        withProgress("Bitbucket bağlantısı test ediliyor…") { bitbucketClient().verifyAccess() }
            .onSuccess { showResult(bitbucketTestResult, true, "Bağlantı başarılı · reviewer olduğunuz açık PR: $it") }
            .onFailure { showResult(bitbucketTestResult, false, "Başarısız: ${it.safeMessage()}") }
    }

    private fun addModel() {
        val typed = model.takeUnless { m -> (0 until modelCombo.itemCount).any { modelCombo.getItemAt(it).toString().equals(m, ignoreCase = true) } }
        val name = Messages.showInputDialog(
            mainPanel,
            "Model adı (gateway'de tanımlı adla birebir aynı, ör. openai/gpt-4.1):",
            "Model Ekle",
            Messages.getQuestionIcon(),
            typed.orEmpty(),
            null,
        )?.trim()
        if (name.isNullOrEmpty()) return
        if (name.any { it.isWhitespace() }) {
            Messages.showErrorDialog(mainPanel, "Model adı boşluk içeremez.", "Model Ekle")
            return
        }
        val existing = (0 until modelCombo.itemCount).map { modelCombo.getItemAt(it).toString() }
            .firstOrNull { it.equals(name, ignoreCase = true) }
        if (existing != null) {
            modelCombo.selectedItem = existing
        } else {
            modelCombo.addItem(name)
            modelCombo.selectedItem = name
        }
        modelTestResult.text = ""
        modelTestResult.icon = null
        updateModelButtons()
    }

    private fun removeSelectedModel() {
        val selected = model
        if (selected.isEmpty() || ReviewSettingsState.isPresetModel(selected)) return
        val index = (0 until modelCombo.itemCount).firstOrNull { modelCombo.getItemAt(it).toString().equals(selected, ignoreCase = true) } ?: return
        val answer = Messages.showYesNoDialog(mainPanel, "'$selected' modeli listeden kaldırılsın mı?", "Modeli Kaldır", Messages.getQuestionIcon())
        if (answer != Messages.YES) return
        modelCombo.removeItemAt(index)
        modelCombo.selectedItem = ReviewSettingsState.DEFAULT_MODEL
        updateModelButtons()
    }

    private fun updateModelButtons() {
        val selected = model
        removeModelBtn.isEnabled = selected.isNotEmpty() && !ReviewSettingsState.isPresetModel(selected) &&
            (0 until modelCombo.itemCount).any { modelCombo.getItemAt(it).toString().equals(selected, ignoreCase = true) }
    }

    private fun testModel() {
        val model = this.model
        withProgress("Model bağlantısı test ediliyor…") {
            val key = typedApiKey.ifEmpty { SecretStore.get(SecretStore.Key.MODEL_API_KEY).orEmpty() }
            val client = LLMClient(aiBaseUrlField.text.trim(), key, Http.client(30, 90, 30, false))
            client.chat(model, listOf(ChatMessage("user", "Sadece OK yaz.")), 0.0)
        }
            .onSuccess { showResult(modelTestResult, true, "Model yanıt verdi ($model): ${it.trim().take(40)}") }
            .onFailure { showResult(modelTestResult, false, "Başarısız: ${it.safeMessage()}") }
    }

    /** Ortak talimat reposunu formdaki değerlerle okur ve önbelleği yeniler. */
    private fun testSharedRules() {
        val repo = SharedRulesRepo.parse(sharedRulesRepoField.text, sharedRulesBranchField.text)
        if (repo == null) {
            showResult(sharedRulesTestResult, false, "Repo PROJE/slug biçiminde veya Bitbucket repo adresi olmalı (ör. SDLC/ai-review-rules).")
            return
        }
        withProgress("Ortak talimat reposu okunuyor…") {
            bitbucketClient().getRawFile(repo.projectKey, repo.slug, "general.md", repo.ref, 256 * 1024)
        }
            .onSuccess { general ->
                SharedInstructions.instance.invalidate()
                if (general == null) {
                    showResult(sharedRulesTestResult, false, "general.md bulunamadı (${repo.projectKey}/${repo.slug}@${repo.branchLabel}). Repo, dal ve okuma yetkisini kontrol edin.")
                } else {
                    showResult(sharedRulesTestResult, true, "Bağlantı başarılı · general.md ${general.size} bayt · önbellek yenilendi")
                }
            }
            .onFailure { showResult(sharedRulesTestResult, false, "Başarısız: ${it.safeMessage()}") }
    }

    private fun clearCredentials() {
        val answer = Messages.showYesNoDialog(
            mainPanel,
            "Kayıtlı Bitbucket token ve model API key silinsin mi?",
            "Kimlik Bilgilerini Sil",
            Messages.getWarningIcon(),
        )
        if (answer != Messages.YES) return
        SecretStore.clearAll()
        updateSecretHints(ReviewSettingsState.instance)
        Messages.showInfoMessage(mainPanel, "Kayıtlı kimlik bilgileri silindi.", "YKB AI Review")
    }

    private fun fetchRepositories() {
        var baseUrl = ""
        withProgress("Bitbucket repoları çekiliyor…") {
            val client = bitbucketClient()
            baseUrl = client.webBaseUrl
            client.listRepositories()
        }
            .onFailure { Messages.showErrorDialog(mainPanel, "Repolar listelenemedi: ${it.safeMessage()}", "Bitbucket") }
            .onSuccess { repos -> chooseRepository(baseUrl, repos) }
    }

    private fun chooseRepository(baseUrl: String, repos: List<BitbucketRepository>) {
        if (repos.isEmpty()) {
            Messages.showInfoMessage(mainPanel, "Erişim yetkiniz olan bir repo bulunamadı.", "Bitbucket")
            return
        }
        val keys = repos.map { ReviewSettingsState.repoKey(baseUrl, it.projectKey, it.slug) }.distinct().sorted().toTypedArray()
        val selected = Messages.showEditableChooseDialog(
            "Özel talimat eklemek istediğiniz repoyu seçin:",
            "Repo Seçimi (${keys.size} repo)",
            Messages.getQuestionIcon(),
            keys,
            keys.first(),
            null,
        )
        if (!selected.isNullOrBlank()) promptForRepoInstruction(selected.trim().lowercase())
    }

    private fun promptForRepoInstruction(key: String) {
        var existingRow = -1
        for (i in 0 until repoInstructionsModel.rowCount) {
            if (repoInstructionsModel.getValueAt(i, 0)?.toString().equals(key, ignoreCase = true)) {
                existingRow = i
                break
            }
        }
        val existing = if (existingRow >= 0) repoInstructionsModel.getValueAt(existingRow, 1)?.toString().orEmpty() else ""

        val area = JBTextArea(existing, 6, 50).apply {
            lineWrap = true
            wrapStyleWord = true
        }
        val panel = JPanel(BorderLayout(0, JBUI.scale(5))).apply {
            add(JBLabel("'$key' reposu için özel review talimatları:"), BorderLayout.NORTH)
            add(JBScrollPane(area).apply { preferredSize = JBUI.size(520, 180) }, BorderLayout.CENTER)
            add(comment("Boş bırakıp kaydederseniz bu repo kuralı silinir."), BorderLayout.SOUTH)
        }
        val dialog = com.intellij.openapi.ui.DialogBuilder(mainPanel).apply {
            setTitle("Repo Talimatı")
            setCenterPanel(panel)
            setPreferredFocusComponent(area)
        }
        if (!dialog.showAndGet()) return

        val text = area.text.trim()
        when {
            existingRow >= 0 && text.isEmpty() -> repoInstructionsModel.removeRow(existingRow)
            existingRow >= 0 -> repoInstructionsModel.setValueAt(text, existingRow, 1)
            text.isNotEmpty() -> repoInstructionsModel.addRow(arrayOf<Any>(key, text))
        }
    }

    private fun row(vararg components: JComponent): JPanel =
        JPanel(FlowLayout(FlowLayout.LEFT, 5, 0)).apply { components.forEach { add(it) } }
}
