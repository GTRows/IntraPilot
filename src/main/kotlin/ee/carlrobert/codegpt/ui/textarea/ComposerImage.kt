package ee.carlrobert.codegpt.ui.textarea

import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.ContentPart
import ee.carlrobert.codegpt.completions.ImageDetails
import ee.carlrobert.codegpt.integrations.WikiFiles
import java.awt.Image
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageOutputStream

internal object ComposerImage {
    fun file(path: Path): ImageDetails {
        require(path.isAbsolute && !path.toString().startsWith("\\\\") &&
            path.fileName.toString().substringAfterLast('.').lowercase() in setOf("png","jpg","jpeg"))
        ee.carlrobert.codegpt.agent.tools.ModelFileAccess.requireAllowed(path.toString())
        require(Files.isRegularFile(path,NOFOLLOW_LINKS) && Files.size(path) in 8..6291456)
        val bytes = Files.newInputStream(path,NOFOLLOW_LINKS).use { it.readNBytes(6291457) }
        return ImageDetails("image/png",WikiFiles.picture(bytes))
    }

    fun clipboard(source: Image): ImageDetails {
        val w = source.getWidth(null)
        val h = source.getHeight(null)
        require(w in 1..4096 && h in 1..4096 && w.toLong() * h <= 6000000)
        val bitmap = BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB)
        val graphics = bitmap.createGraphics()
        try { require(graphics.drawImage(source,0,0,null)) } finally { graphics.dispose() }
        val output = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(output).use { require(ImageIO.write(bitmap,"png",it)) }
        require(output.size() <= 4194304)
        return ImageDetails("image/png",output.toByteArray())
    }

    fun parts(text: String, image: ImageDetails): List<ContentPart> {
        require(image.mediaType == "image/png" && image.data.size in 8..4194304)
        return listOf(ContentPart.Text(text), ContentPart.Image(content = AttachmentContent.Binary.Bytes(image.data),
            format = "png", mimeType = image.mediaType, fileName = "image.png"))
    }
}
