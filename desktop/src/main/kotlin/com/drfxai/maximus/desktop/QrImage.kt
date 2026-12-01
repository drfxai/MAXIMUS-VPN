package com.drfxai.maximus.desktop

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.GenericMultipleBarcodeReader
import com.google.zxing.qrcode.QRCodeReader
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import javax.imageio.ImageIO

/**
 * QR codes in an image file (PNG, JPEG, BMP, GIF): a screenshot or photo of a share-link QR code. Decoded on this PC
 * with ZXing (the Android app's QR library); the image is only read, never uploaded or kept.
 */
object QrImage {
    const val MAX_BYTES = 20L * 1024 * 1024
    private const val MAX_SIDE = 2400

    /** The texts of every QR code in [file], in reading order; empty when it holds none. */
    fun decode(file: File): List<String> {
        if (!file.isFile) throw IOException("file not found")
        if (file.length() > MAX_BYTES) throw IOException("image is larger than 20 MiB")
        val img = ImageIO.read(file) ?: throw IOException("not a supported image (PNG, JPEG, BMP or GIF)")
        return decode(img)
    }

    fun decode(image: BufferedImage): List<String> {
        val img = scaled(image)
        val px = IntArray(img.width * img.height)
        img.getRGB(0, 0, img.width, img.height, px, 0, img.width)
        val hints = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(img.width, img.height, px)))
        val found = try {
            GenericMultipleBarcodeReader(QRCodeReader()).decodeMultiple(bitmap, hints).toList()
        } catch (_: NotFoundException) { emptyList() }
        return found.sortedWith(compareBy({ it.resultPoints?.firstOrNull()?.y ?: 0f }, { it.resultPoints?.firstOrNull()?.x ?: 0f }))
            .map { it.text.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    /** Very large photos are scaled down first (faster, and ZXing finds codes as well at this size). */
    private fun scaled(src: BufferedImage): BufferedImage {
        val side = maxOf(src.width, src.height)
        val k = if (side > MAX_SIDE) MAX_SIDE.toDouble() / side else 1.0
        val w = (src.width * k).toInt().coerceAtLeast(1); val h = (src.height * k).toInt().coerceAtLeast(1)
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.color = java.awt.Color.WHITE; g.fillRect(0, 0, w, h)
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(src, 0, 0, w, h, null); g.dispose()
        return out
    }
}
