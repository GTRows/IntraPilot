// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service.custom.template

enum class CustomServiceChatCompletionTemplate(val url:String,val headers:MutableMap<String,String>,val body:MutableMap<String,Any>) {
    INTERNAL("",mutableMapOf("Content-Type" to "application/json"),mutableMapOf("stream" to true));
}
