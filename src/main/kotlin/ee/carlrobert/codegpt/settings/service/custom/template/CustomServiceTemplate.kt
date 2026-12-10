// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service.custom.template

enum class CustomServiceTemplate(val providerName:String,val docsUrl:String,val chatCompletionTemplate:CustomServiceChatCompletionTemplate,val codeCompletionTemplate:CustomServiceCodeCompletionTemplate?=null) {
    INTERNAL("Internal AI","",CustomServiceChatCompletionTemplate.INTERNAL,CustomServiceCodeCompletionTemplate.INTERNAL);
    override fun toString():String=providerName
}
