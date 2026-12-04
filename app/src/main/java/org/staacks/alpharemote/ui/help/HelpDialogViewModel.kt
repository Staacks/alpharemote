package org.staacks.alpharemote.ui.help

import androidx.lifecycle.ViewModel
import org.staacks.alpharemote.R

class HelpDialogViewModel: ViewModel() {
    var titleId: Int = R.id.help_title
    var textId: Int = R.id.help_text
    var linkLabelId: Int? = null
    var linkUrlId: Int? = null
}