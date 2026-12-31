package ee.carlrobert.codegpt.agent.learning

import com.intellij.ide.highlighter.JavaFileType
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.util.PsiTreeUtil
import ee.carlrobert.codegpt.agent.context.ReviewMemory
import ee.carlrobert.codegpt.agent.context.contextDigest
import ee.carlrobert.codegpt.agent.tools.ReadTool

internal enum class Facet(val yes: String, val no: String) {
    NULL("requires null", "rejects null"),
    ZERO("lower bound includes zero", "lower bound excludes zero"),
    ASSERT("asserts true", "asserts false"),
    CONSTANT("declares true", "declares false"),
    RETURN("returns literal true", "returns literal false")
}

internal enum class Finding { YES, NO, BOTH }

internal data class JavaFact(val subject: String, val facet: Facet, val value: Finding) {
    val key = ReviewMemory.key(listOf(subject, facet.name))
    val label get() = when (value) {
        Finding.YES -> facet.yes
        Finding.NO -> facet.no
        Finding.BOTH -> facet.yes + " / " + facet.no
    }
}

internal object JavaEvidence {
    private val prefixes = listOf("javax.validation.constraints.", "jakarta.validation.constraints.")
    private val name = Regex("[A-Za-z_][A-Za-z0-9_]{0,95}")

    fun pageDigest(page: ReadTool.Result.Success): String? {
        if (page.clipped || page.truncated || page.unsaved || page.endLine != null ||
            (page.startLine ?: 1) != 1 || page.content.length > 131072 || page.lineCount !in 1..8192) return null
        val lines = page.content.split('\n')
        if (lines.size != page.lineCount) return null
        val text = lines.mapIndexed { index, line ->
            val prefix = (index + 1).toString() + "\t"
            if (!line.startsWith(prefix)) return null
            line.removePrefix(prefix)
        }.joinToString("\n")
        return sourceDigest(text)
    }

    fun sourceDigest(text: String) =
        contextDigest(text.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n'))

    fun read(project: Project, text: String): List<JavaFact>? {
        if (text.length !in 1..65536 || "\\u" in text) return null
        return runReadAction {
            val file = PsiFileFactory.getInstance(project)
                .createFileFromText("Evidence.java", JavaFileType.INSTANCE, text) as? PsiJavaFile
                ?: return@runReadAction null
            if (PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null) return@runReadAction null
            if (PsiTreeUtil.findChildrenOfType(file, com.intellij.psi.PsiClass::class.java)
                    .any { it.isAnnotationType }) return@runReadAction null
            val imports = file.importList?.importStatements.orEmpty().filterNot { it.isOnDemand }
                .mapNotNull { it.qualifiedName }.groupBy { it.substringAfterLast('.') }
            val all = linkedMapOf<Pair<String, Facet>, Finding>()
            fun add(subject: String, facet: Facet, yes: Boolean) {
                val key = subject to facet
                val value = if (yes) Finding.YES else Finding.NO
                val previous = all[key]
                all[key] = if (previous == null || previous == value) value else Finding.BOTH
            }
            for (type in file.classes) {
                val owner = type.qualifiedName ?: continue
                if (owner.length > 200 || !owner.split('.').all(name::matches)) continue
                for (field in type.fields) {
                    if (!name.matches(field.name)) continue
                    val subject = owner + "#" + field.name
                    if (field.hasModifierProperty(PsiModifier.STATIC) && field.hasModifierProperty(PsiModifier.FINAL) &&
                        field.typeElement?.text == "boolean") {
                        val literal = (field.initializer as? PsiLiteralExpression)?.value
                        if (literal is Boolean) add(subject, Facet.CONSTANT, literal)
                    }
                    for (annotation in field.modifierList?.annotations.orEmpty()) {
                        val ref = annotation.nameReferenceElement?.text ?: continue
                        val full = if ('.' in ref) ref else imports[ref]?.singleOrNull() ?: continue
                        if (prefixes.none { full == it + full.substringAfterLast('.') }) continue
                        val kind = full.substringAfterLast('.')
                        if (kind == "DecimalMin") {
                            zeroBound(annotation)?.let { add(subject, Facet.ZERO, it) }
                            continue
                        }
                        if (annotation.parameterList.attributes.isNotEmpty()) continue
                        when (kind) {
                            "Null", "NotNull" -> add(subject, Facet.NULL, kind == "Null")
                            "AssertTrue", "AssertFalse" -> add(subject, Facet.ASSERT, kind == "AssertTrue")
                            "Positive", "PositiveOrZero" -> add(subject, Facet.ZERO, kind == "PositiveOrZero")
                        }
                    }
                }
                for (method in type.methods) {
                    if (!name.matches(method.name) || method.parameterList.parametersCount != 0 ||
                        method.returnTypeElement?.text != "boolean") continue
                    val statement = method.body?.statements?.singleOrNull() as? PsiReturnStatement ?: continue
                    val literal = (statement.returnValue as? PsiLiteralExpression)?.value
                    if (literal is Boolean) add(owner + "#" + method.name + "()", Facet.RETURN, literal)
                }
            }
            if (all.size > 32) null else all.map { (key, value) -> JavaFact(key.first, key.second, value) }
        }
    }


    private val statuses = mapOf(
        "OK" to 200, "CREATED" to 201, "ACCEPTED" to 202, "NO_CONTENT" to 204,
        "BAD_REQUEST" to 400, "UNAUTHORIZED" to 401, "FORBIDDEN" to 403, "NOT_FOUND" to 404,
        "METHOD_NOT_ALLOWED" to 405, "CONFLICT" to 409, "GONE" to 410, "PRECONDITION_FAILED" to 412,
        "UNSUPPORTED_MEDIA_TYPE" to 415, "EXPECTATION_FAILED" to 417, "UNPROCESSABLE_ENTITY" to 422,
        "TOO_MANY_REQUESTS" to 429, "INTERNAL_SERVER_ERROR" to 500, "BAD_GATEWAY" to 502,
        "SERVICE_UNAVAILABLE" to 503, "GATEWAY_TIMEOUT" to 504
    )

    fun bindings(project: Project, text: String, facts: List<JavaFact>): List<SourceBinding> = runReadAction {
        val file = PsiFileFactory.getInstance(project)
            .createFileFromText("Evidence.java", JavaFileType.INSTANCE, text) as? PsiJavaFile
            ?: return@runReadAction emptyList()
        val imports = file.importList?.importStatements.orEmpty().filterNot { it.isOnDemand }
            .mapNotNull { it.qualifiedName }.groupBy { it.substringAfterLast('.') }
        val declared = PsiTreeUtil.findChildrenOfType(file, com.intellij.psi.PsiClass::class.java).mapNotNull { it.name }
        fun qualified(ref: String): String? = when {
            '.' in ref -> ref
            ref in declared -> null
            else -> imports[ref]?.singleOrNull()
        }
        val result = facts.filter { it.value != Finding.BOTH }.mapTo(mutableListOf()) {
            SourceBinding(it.subject, it.facet.name, it.label, it.subject, setOf(
                it.subject.substringBefore('#').substringAfterLast('.'), it.subject.substringAfter('#').removeSuffix("()")))
        }
        for (type in file.classes) {
            val owner = type.qualifiedName ?: continue
            if (owner.length > 200 || !owner.split('.').all(name::matches)) continue
            val overloaded = type.methods.groupingBy { it.name }.eachCount()
            for (method in type.methods) {
                if (method.isConstructor || method.body == null || !name.matches(method.name) ||
                    overloaded[method.name] != 1) continue
                fun attribute(kind: String, alias: String): com.intellij.psi.PsiAnnotationMemberValue? {
                    val annotation = method.modifierList.annotations.singleOrNull {
                        qualified(it.nameReferenceElement?.text.orEmpty()) == "org.springframework.web.bind.annotation.$kind"
                    } ?: return null
                    val pair = annotation.parameterList.attributes.singleOrNull() ?: return null
                    if (pair.name != null && pair.name != "value" && pair.name != alias) return null
                    val value = pair.value
                    return if (value is com.intellij.psi.PsiArrayInitializerMemberValue) value.initializers.singleOrNull() else value
                }
                val literal = attribute("ExceptionHandler", "exception") as? com.intellij.psi.PsiClassObjectAccessExpression
                    ?: continue
                val exception = literal.operand.text
                if (exception.length > 200 || !exception.split('.').all(name::matches)) continue
                val simple = exception.substringAfterLast('.')
                val subject = when {
                    '.' in exception -> exception
                    imports[simple] != null -> imports[simple]?.singleOrNull() ?: continue
                    else -> exception
                }
                if (subject.length > 200 || !subject.split('.').all(name::matches)) continue
                val ref = attribute("ResponseStatus", "code") as? com.intellij.psi.PsiReferenceExpression ?: continue
                if (ref.qualifierExpression?.text == "HttpStatus" && type.fields.any { it.name == "HttpStatus" }) continue
                if (qualified(ref.qualifierExpression?.text ?: continue) != "org.springframework.http.HttpStatus") continue
                val status = ref.referenceName ?: continue
                val code = statuses[status] ?: continue
                val symbol = "$owner#" + method.name
                result += SourceBinding(subject, "declares HTTP", "$code ($status)", symbol,
                    setOf(simple, owner.substringAfterLast('.'), method.name, status, code.toString()))
            }
        }
        result.takeIf { it.size <= 32 }.orEmpty()
    }

    private fun zeroBound(annotation: PsiAnnotation): Boolean? {
        val args = annotation.parameterList.attributes
        val values = args.associate { (it.name ?: "value") to (it.value as? PsiLiteralExpression)?.value }
        if (values.size != args.size || values.keys.any { it != "value" && it != "inclusive" }) return null
        val number = values["value"] as? String ?: return null
        if (!number.matches(Regex("0(?:\\.0+)?"))) return null
        return if ("inclusive" in values) values["inclusive"] as? Boolean else true
    }
}
