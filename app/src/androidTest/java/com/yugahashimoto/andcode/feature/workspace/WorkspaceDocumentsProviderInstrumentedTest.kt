package com.yugahashimoto.andcode.feature.workspace

import android.content.Intent
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceDocumentsProviderInstrumentedTest {
    /**
     * The file picker and file managers list only providers that answer [DocumentsContract.PROVIDER_INTERFACE]
     * (#893): a provider declared under any other action never shows up there.
     */
    @Test
    fun workspaceProviderIsListedAsADocumentsProvider() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val authorities =
            context.packageManager
                .queryIntentContentProviders(Intent(DocumentsContract.PROVIDER_INTERFACE), 0)
                .mapNotNull { it.providerInfo?.authority }
        assertTrue(authorities.toString(), WorkspaceDocumentsProvider.authority(context) in authorities)
    }
}
