// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent

import ee.carlrobert.codegpt.ui.textarea.header.tag.TagDetails
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.util.*

@Serializable
class MessageWithContext(
    val text: String,
    @Transient
    val tags: List<TagDetails> = emptyList(),
    val uiVisible: Boolean = true,
    val uiText: String = text,
    @Transient
    val pinnedContext: String? = null
) {

    @Transient
    val id: UUID = UUID.randomUUID()

    @Transient
    @Volatile
    internal var steer = false

    @Transient
    @Volatile
    internal var held = false

    @Transient
    internal var resumeChild: UUID? = null

    @Transient internal var image: ee.carlrobert.codegpt.completions.ImageDetails? = null
    @Transient internal var readOnly = false
    @Transient internal var delegateTo: String? = null

    @Transient
    internal var submittedLinks: List<ee.carlrobert.codegpt.integrations.IntegrationLink> = emptyList()
}
