package com.dmitrybrant.modelviewer

import android.Manifest
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContentResolverCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.dmitrybrant.modelviewer.blend.BlendModel
import com.dmitrybrant.modelviewer.databinding.ActivityMainBinding
import com.dmitrybrant.modelviewer.cardboard.ModelCardboardActivity
import com.dmitrybrant.modelviewer.fbx.FbxModel
import com.dmitrybrant.modelviewer.gltf.GltfModel
import com.dmitrybrant.modelviewer.obj.ObjModel
import com.dmitrybrant.modelviewer.ply.PlyModel
import com.dmitrybrant.modelviewer.stl.StlModel
import com.dmitrybrant.modelviewer.threemf.ThreeMfModel
import com.dmitrybrant.modelviewer.util.Util.closeSilently
import com.dmitrybrant.modelviewer.vdb.VdbLoader
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.*
import kotlin.math.max

/*
* Copyright 2017-2025 Dmitry Brant. All rights reserved.
*
* Licensed under the Apache License, Version 2.0 (the "License");
* you may not use this file except in compliance with the License.
* You may obtain a copy of the License at
*
*   http://www.apache.org/licenses/LICENSE-2.0
*
* Unless required by applicable law or agreed to in writing, software
* distributed under the License is distributed on an "AS IS" BASIS,
* WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
* See the License for the specific language governing permissions and
* limitations under the License.
*/
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var sampleModels: List<String>
    private var sampleModelIndex = 0
    private var modelView: ModelSurfaceView? = null

    private val openDocumentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode != RESULT_OK) {
            return@registerForActivityResult
        }
        // Several files may be selected: a model along with the files that it uses, such as textures.
        val uris = mutableListOf<Uri>()
        it.data?.clipData?.let { clipData ->
            for (i in 0 until clipData.itemCount) {
                uris.add(clipData.getItemAt(i).uri)
            }
        }
        if (uris.isEmpty()) {
            it.data?.data?.let { uri -> uris.add(uri) }
        }
        uris.forEach { uri -> grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        if (uris.isNotEmpty()) {
            beginLoadModel(uris)
        }
    }

    private val loadPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) {
            intent.data?.let { beginLoadModel(listOf(it)) }
        } else {
            Toast.makeText(this, R.string.read_permission_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private val vrPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Without the permission, VR mode uses the default viewer.
        startActivity(Intent(this, ModelCardboardActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.enableEdgeToEdge(window)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.mainToolbar)

        binding.progressBar.isVisible = false
        binding.actionButton.setOnClickListener { startVrActivity() }

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val newStatusBarInsets = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val newNavBarInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val newCaptionBarInsets = insets.getInsets(WindowInsetsCompat.Type.captionBar())
            val newSystemBarInsets = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val topInset = max(max(max(newStatusBarInsets.top, newCaptionBarInsets.top), newSystemBarInsets.top), newNavBarInsets.top)
            val bottomInset = max(max(max(newStatusBarInsets.bottom, newCaptionBarInsets.bottom), newSystemBarInsets.bottom), newNavBarInsets.bottom)
            binding.mainToolbarContainer.updatePadding(top = topInset)
            binding.actionButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = bottomInset
                leftMargin = newNavBarInsets.left
                rightMargin = newNavBarInsets.right
            }
            binding.progressBar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = bottomInset
                leftMargin = newNavBarInsets.left
                rightMargin = newNavBarInsets.right
            }
            insets
        }

        sampleModels = assets.list("")!!.filter { it.endsWith(".stl") }

        val uri = intent.data
        if (uri != null && savedInstanceState == null) {
            // Only files that are given by their paths need permission to be read.
            if (uri.scheme == "file" && needsReadPermission()) {
                loadPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
            } else {
                beginLoadModel(listOf(uri))
            }
        }
    }

    override fun onStart() {
        super.onStart()
        createNewModelView(ModelViewerApplication.currentModel)
        if (ModelViewerApplication.currentModel != null) {
            title = ModelViewerApplication.currentModel!!.title
        }
    }

    override fun onPause() {
        super.onPause()
        modelView?.onPause()
    }

    override fun onResume() {
        super.onResume()
        modelView?.onResume()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.menu_open_model -> {
                beginOpenModel()
                true
            }
            R.id.menu_load_sample -> {
                loadSampleModel()
                true
            }
            R.id.menu_about -> {
                showAboutDialog()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    /** Whether reading shared storage requires a permission that isn't granted yet. Since Android 10, the permission has no use here. */
    private fun needsReadPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
    }

    private fun beginOpenModel() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        openDocumentLauncher.launch(intent)
    }

    private fun createNewModelView(model: Model?) {
        if (modelView != null) {
            binding.containerView.removeView(modelView)
        }
        modelView = ModelSurfaceView(this, model)
        binding.containerView.addView(modelView, 0)
    }

    /**
     * Loads a model from the first of the given files that looks like a model, and makes any other
     * files available to it (e.g. the materials and textures of an OBJ model).
     */
    private fun beginLoadModel(uris: List<Uri>) {
        lifecycleScope.launch(CoroutineExceptionHandler { _, throwable ->
            throwable.printStackTrace()
            binding.progressBar.isVisible = false
            Toast.makeText(applicationContext, getString(R.string.open_model_error, throwable.message), Toast.LENGTH_SHORT).show()
        }) {
            binding.progressBar.isVisible = true

            var model: Model? = null
            var resources: UriModelResources? = null
            withContext(Dispatchers.IO) {
                var stream: InputStream? = null
                try {
                    val cr = applicationContext.contentResolver
                    val fileNames = uris.map { getFileName(cr, it).orEmpty() }
                    val modelIndex = fileNames.indexOfFirst { name ->
                        MODEL_EXTENSIONS.any { name.lowercase(Locale.ROOT).endsWith(it) }
                    }.coerceAtLeast(0)
                    val uri = uris[modelIndex]
                    val fileName = fileNames[modelIndex]
                    val selectedFiles = uris.indices.filter { it != modelIndex }
                        .associate { fileNames[it].lowercase(Locale.ROOT) to uris[it] }

                    var modelUrl: HttpUrl? = null
                    stream = if ("http" == uri.scheme || "https" == uri.scheme) {
                        val client = OkHttpClient()
                        val request: Request = Request.Builder().url(uri.toString()).build()
                        val response = client.newCall(request).execute()
                        // Files that the model refers to are relative to where it ended up (after any redirects).
                        modelUrl = response.request.url

                        // TODO: figure out how to NOT need to read the whole file at once.
                        ByteArrayInputStream(response.body.bytes())
                    } else {
                        cr.openInputStream(uri)
                    }
                    resources = UriModelResources(cr, uri, selectedFiles, modelUrl)
                    if (stream != null) {
                        if (fileName.isNotEmpty()) {
                            model = when {
                                fileName.lowercase(Locale.ROOT).endsWith(".stl") -> {
                                    StlModel(stream)
                                }
                                fileName.lowercase(Locale.ROOT).endsWith(".obj") -> {
                                    ObjModel(stream, resources)
                                }
                                fileName.lowercase(Locale.ROOT).endsWith(".ply") -> {
                                    PlyModel(stream)
                                }
                                fileName.lowercase(Locale.ROOT).endsWith(".vdb") -> {
                                    VdbLoader.load(stream)
                                }
                                fileName.lowercase(Locale.ROOT).endsWith(".3mf") -> {
                                    ThreeMfModel(stream)
                                }
                                fileName.lowercase(Locale.ROOT).endsWith(".fbx") -> {
                                    FbxModel(stream, resources)
                                }
                                fileName.lowercase(Locale.ROOT).endsWith(".glb") || fileName.lowercase(Locale.ROOT).endsWith(".gltf") -> {
                                    GltfModel(stream, resources)
                                }
                                fileName.lowercase(Locale.ROOT).endsWith(".blend") -> {
                                    BlendModel(stream, resources)
                                }
                                else -> {
                                    // assume it's STL.
                                    StlModel(stream)
                                }
                            }
                            model.title = fileName
                        } else {
                            // assume it's STL.
                            // TODO: autodetect file type by reading contents?
                            model = StlModel(stream)
                        }
                    }
                    model!!
                } finally {
                    closeSilently(stream)
                }
            }
            model?.let {
                setCurrentModel(it, resources?.missingFiles.orEmpty().distinct())
            }
            binding.progressBar.isVisible = false
        }
    }

    private fun getFileName(cr: ContentResolver, uri: Uri): String? {
        if ("content" == uri.scheme) {
            val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
            ContentResolverCompat.query(cr, uri, projection, null, null, null, null as CancellationSignal?)?.use { metaCursor ->
                if (metaCursor.moveToFirst()) {
                    return metaCursor.getString(0)
                }
            }
        }
        return uri.lastPathSegment
    }

    private fun setCurrentModel(model: Model, missingFiles: List<String> = emptyList()) {
        ModelViewerApplication.currentModel = model
        createNewModelView(model)
        if (missingFiles.isNotEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.open_model_missing_files_title)
                .setMessage(getString(R.string.open_model_missing_files, missingFiles.joinToString("\n")))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        } else {
            Toast.makeText(applicationContext, R.string.open_model_success, Toast.LENGTH_SHORT).show()
        }
        title = model.title
        binding.progressBar.isVisible = false
    }

    private fun startVrActivity() {
        if (ModelViewerApplication.currentModel == null) {
            Toast.makeText(this, R.string.view_vr_not_loaded, Toast.LENGTH_SHORT).show()
        } else if (needsReadPermission()) {
            // Before Android 10, the Cardboard SDK keeps the parameters of the user's viewer in shared storage.
            vrPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            startActivity(Intent(this, ModelCardboardActivity::class.java))
        }
    }

    private fun loadSampleModel() {
        try {
            val stream = assets.open(sampleModels[sampleModelIndex++ % sampleModels.size])
            setCurrentModel(StlModel(stream))
            stream.close()
        } catch (e: IOException) {
            e.printStackTrace()
        }
    }

    private fun showAboutDialog() {
        MaterialAlertDialogBuilder(this)
                .setTitle(R.string.app_name)
                .setMessage(R.string.about_text)
                .setPositiveButton(android.R.string.ok, null)
                .show()
    }

    companion object {
        private val MODEL_EXTENSIONS = listOf(".stl", ".obj", ".ply", ".vdb", ".3mf", ".fbx", ".glb", ".gltf", ".blend")
    }
}
