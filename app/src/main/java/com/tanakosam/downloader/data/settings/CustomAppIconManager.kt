package com.tanakosam.downloader.data.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.tanakosam.downloader.MainActivity
import java.io.File
import java.io.FileOutputStream

/**
 * User-uploaded custom app icon.
 *
 * Android does not allow an installed app's manifest icon (or an activity-alias icon) to be
 * replaced with an arbitrary runtime bitmap. The supported way to show a user-supplied icon on
 * the home screen is a pinned launcher shortcut: the user picks a photo, crops/zooms it in-app
 * to a square, and the app pins a "Tana Kosam" shortcut using that crop as an adaptive icon.
 *
 * The cropped square is also saved internally so Settings can show it as a preview.
 */
object CustomAppIconManager {
    private const val TAG = "CustomAppIconManager"
    private const val FILE_NAME = "custom_app_icon.png"
    private const val SHORTCUT_ID = "tanakosam_custom_icon"
    private const val ICON_SIZE_PX = 432 // 108dp at xxxhdpi (4x)

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun hasIcon(context: Context): Boolean = file(context).exists()

    /** Loads the saved cropped square (432x432), or null when none was saved yet. */
    fun load(context: Context): Bitmap? {
        val f = file(context)
        if (!f.exists()) return null
        return try {
            BitmapFactory.decodeFile(f.absolutePath)
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to read saved custom icon", t)
            null
        }
    }

    /** Saves the cropped square as a 432x432 PNG. */
    fun save(context: Context, croppedSquare: Bitmap): Boolean {
        return try {
            val square = if (croppedSquare.width == ICON_SIZE_PX && croppedSquare.height == ICON_SIZE_PX) {
                croppedSquare
            } else {
                Bitmap.createScaledBitmap(croppedSquare, ICON_SIZE_PX, ICON_SIZE_PX, true)
            }
            FileOutputStream(file(context)).use { out ->
                square.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (square !== croppedSquare) square.recycle()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to save custom icon", t)
            false
        }
    }

    /**
     * Builds the 108dp adaptive-icon layer: the crop is placed in the central 72dp safe zone
     * so the launcher's mask (circle / squircle / rounded square) doesn't cut off the picture.
     */
    private fun buildAdaptiveLayer(square: Bitmap): Bitmap {
        val size = ICON_SIZE_PX
        val layer = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(layer)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val safe = size * 2f / 3f
        val offset = (size - safe) / 2f
        canvas.drawBitmap(square, null, RectF(offset, offset, offset + safe, offset + safe), paint)
        return layer
    }

    /**
     * Asks the launcher to pin a shortcut with the custom icon. Returns false when the
     * launcher does not support pinned shortcuts (or the request failed).
     */
    fun pinShortcut(context: Context, square: Bitmap): Boolean {
        return try {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
                return false
            }
            val intent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val layer = buildAdaptiveLayer(square)
            val shortcut = ShortcutInfoCompat.Builder(context, SHORTCUT_ID)
                .setShortLabel("Tana Kosam")
                .setLongLabel("Tana Kosam")
                .setIcon(IconCompat.createWithAdaptiveBitmap(layer))
                .setIntent(intent)
                .setActivity(ComponentName(context, MainActivity::class.java))
                .build()
            ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to pin custom icon shortcut", t)
            false
        }
    }
}
