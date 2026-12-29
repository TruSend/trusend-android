package ai.trusend.sdk

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/** Lets the camera app write a photo and other apps open a file of the conversation, one file per grant. */
internal class TruSendFileProvider : FileProvider() {
    companion object {
        fun uri(context: Context, file: File): Uri = getUriForFile(context, "${context.packageName}.trusend.files", file)
    }
}
