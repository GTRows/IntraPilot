// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service.custom.template

enum class CustomServiceCodeCompletionTemplate(val url:String,val headers:MutableMap<String,String>,val body:MutableMap<String,Any>,val parseResponseAsChatCompletions:Boolean=false) {
    INTERNAL("",mutableMapOf("Content-Type" to "application/json"),mutableMapOf("prompt" to "${'$'}FIM_PROMPT","stream" to false));
}
