package com.ykb.review.config

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.ykb.review.review.AutomaticReviewService
import javax.swing.JComponent

/**
 * Uygulama seviyesinde ayar sayfası (Settings → Tools → YKB AI Code Review).
 * Ayarlar uygulama geneli olduğu için proje parametresi almaz; bildirimlerden proje olmadan da açılabilir.
 */
class ReviewSettingsConfigurable : Configurable {

    private var ui: ReviewSettingsComponent? = null

    override fun getDisplayName(): String = "YKB AI Code Review"

    override fun createComponent(): JComponent {
        val component = ReviewSettingsComponent()
        ui = component
        reset()
        return component.mainPanel
    }

    override fun isModified(): Boolean {
        val s = ReviewSettingsState.instance
        val ui = ui ?: return false
        return ui.bitbucketUrlField.text.trim() != s.bitbucketBaseUrl ||
            ui.typedBitbucketToken.isNotEmpty() ||
            ui.typedApiKey.isNotEmpty() ||
            ui.autoReviewEnabledCheck.isSelected != s.automaticReviewEnabled ||
            ui.interval != s.automaticReviewIntervalMinutes ||
            ui.includeOwnPullRequestsCheck.isSelected != s.includeOwnPullRequests ||
            ui.aiBaseUrlField.text.trim() != s.aiBaseUrl ||
            ui.model != s.modelName ||
            ui.customModels != s.customModels ||
            ui.extraInstructionsArea.text.trim() != s.extraInstructions ||
            ui.publicationModeCombo.selectedItem != s.publicationMode ||
            ui.openDiffAfterReviewCheck.isSelected != s.openDiffAfterReview ||
            ui.showInlaysCheck.isSelected != s.showFindingInlays ||
            ui.repoInstructions() != s.repoInstructions.filterValues { it.isNotBlank() } ||
            ui.sharedRulesRepoField.text.trim() != s.sharedRulesRepo ||
            ui.sharedRulesBranchField.text.trim() != s.sharedRulesBranch ||
            ui.minConfidenceCombo.selectedItem != s.minConfidence ||
            ui.contextLines != s.contextLines ||
            ui.enclosingContextCheck.isSelected != s.enclosingContext ||
            ui.verificationEnabledCheck.isSelected != s.verificationEnabled ||
            ui.verificationMinScore != s.verificationMinScore ||
            ui.incrementalReviewCheck.isSelected != s.incrementalReview
    }

    override fun apply() {
        val s = ReviewSettingsState.instance
        val ui = ui ?: return

        val bitbucketUrl: String
        val aiUrl: String
        val model: String
        try {
            bitbucketUrl = ConfigValidation.bitbucketBaseUrl(ui.bitbucketUrlField.text)
            aiUrl = ConfigValidation.modelBaseUrl(ui.aiBaseUrlField.text)
            model = ConfigValidation.modelName(ui.model, "Model")
            ConfigValidation.interval(ui.interval)
            val sharedRepo = ui.sharedRulesRepoField.text.trim()
            if (sharedRepo.isNotEmpty() && SharedRulesRepo.parse(sharedRepo, ui.sharedRulesBranchField.text) == null) {
                throw ConfigurationError("Ortak talimat reposu PROJE/slug biçiminde veya Bitbucket repo adresi olmalıdır (ör. SDLC/ai-review-rules).")
            }
        } catch (e: ConfigurationError) {
            throw ConfigurationException(e.message, "YKB AI Code Review")
        }

        val tokenAvailable = ui.typedBitbucketToken.isNotEmpty() || s.bitbucketTokenStored || s.bitbucketToken.isNotBlank()
        if (ui.autoReviewEnabledCheck.isSelected && !tokenAvailable) {
            throw ConfigurationException("Auto PR Review için önce Bitbucket access token girilmelidir.", "YKB AI Code Review")
        }

        s.bitbucketBaseUrl = bitbucketUrl
        s.aiBaseUrl = aiUrl
        s.modelName = model
        // Elle yazılıp listeye eklenmemiş model de kaydedilsin.
        s.customModels = ReviewSettingsState.mergeModels(ui.customModels + model)
            .filterNot { ReviewSettingsState.isPresetModel(it) }
            .toMutableList()
        ui.setModels(s.customModels, model)
        s.automaticReviewEnabled = ui.autoReviewEnabledCheck.isSelected
        s.automaticReviewIntervalMinutes = ui.interval
        s.includeOwnPullRequests = ui.includeOwnPullRequestsCheck.isSelected
        s.extraInstructions = ui.extraInstructionsArea.text.trim()
        s.publicationMode = (ui.publicationModeCombo.selectedItem as? String) ?: ReviewSettingsState.PUBLICATION_ASK
        s.openDiffAfterReview = ui.openDiffAfterReviewCheck.isSelected
        s.showFindingInlays = ui.showInlaysCheck.isSelected
        s.repoInstructions = ui.repoInstructions().toMutableMap()
        s.sharedRulesRepo = ui.sharedRulesRepoField.text.trim()
        s.sharedRulesBranch = ui.sharedRulesBranchField.text.trim()
        s.minConfidence = (ui.minConfidenceCombo.selectedItem as? String) ?: "medium"
        s.contextLines = ui.contextLines.coerceIn(0, 200)
        s.enclosingContext = ui.enclosingContextCheck.isSelected
        s.verificationEnabled = ui.verificationEnabledCheck.isSelected
        s.verificationMinScore = ui.verificationMinScore.coerceIn(0, 10)
        s.incrementalReview = ui.incrementalReviewCheck.isSelected
        SharedInstructions.instance.invalidate()

        // Gizli bilgiler yalnızca yeni değer yazıldıysa güncellenir.
        if (ui.typedBitbucketToken.isNotEmpty()) SecretStore.set(SecretStore.Key.BITBUCKET_TOKEN, ui.typedBitbucketToken)
        if (ui.typedApiKey.isNotEmpty()) SecretStore.set(SecretStore.Key.MODEL_API_KEY, ui.typedApiKey)
        ui.updateSecretHints(s)

        AutomaticReviewService.getInstance().restartTimer()
    }

    override fun reset() {
        val s = ReviewSettingsState.instance
        val ui = ui ?: return
        ui.bitbucketUrlField.text = s.bitbucketBaseUrl
        ui.aiBaseUrlField.text = s.aiBaseUrl
        ui.setModels(s.customModels, s.modelName)
        ui.autoReviewEnabledCheck.isSelected = s.automaticReviewEnabled
        ui.autoReviewIntervalSpinner.value = s.automaticReviewIntervalMinutes.coerceIn(1, 1440)
        ui.includeOwnPullRequestsCheck.isSelected = s.includeOwnPullRequests
        ui.extraInstructionsArea.text = s.extraInstructions
        ui.publicationModeCombo.selectedItem = s.publicationMode
        ui.openDiffAfterReviewCheck.isSelected = s.openDiffAfterReview
        ui.showInlaysCheck.isSelected = s.showFindingInlays
        ui.setRepoInstructions(s.repoInstructions.filterValues { it.isNotBlank() })
        ui.sharedRulesRepoField.text = s.sharedRulesRepo
        ui.sharedRulesBranchField.text = s.sharedRulesBranch
        ui.minConfidenceCombo.selectedItem = s.minConfidence
        ui.contextLinesSpinner.value = s.contextLines.coerceIn(0, 200)
        ui.enclosingContextCheck.isSelected = s.enclosingContext
        ui.verificationEnabledCheck.isSelected = s.verificationEnabled
        ui.verificationMinScoreSpinner.value = s.verificationMinScore.coerceIn(0, 10)
        ui.incrementalReviewCheck.isSelected = s.incrementalReview
        ui.updateSecretHints(s)
        ui.syncDependentState()
    }

    override fun disposeUIResources() {
        ui = null
    }
}
