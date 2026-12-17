package com.example.campus_inspection

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.*
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File

private fun Context.importJpeg(uri: Uri):String {
    val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
    contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it,null,bounds) }
    require(bounds.outWidth>0 && bounds.outHeight>0)
    val opts=BitmapFactory.Options().apply { inSampleSize=1 }
    while(maxOf(bounds.outWidth,bounds.outHeight)/opts.inSampleSize>2400) opts.inSampleSize*=2
    val bitmap=contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it,null,opts) } ?: error("无法读取照片")
    val matrix=Matrix()
    runCatching {
        contentResolver.openInputStream(uri)?.use {
            val exif=ExifInterface(it)
            if(exif.isFlipped) matrix.postScale(-1f,1f)
            matrix.postRotate(exif.rotationDegrees.toFloat())
        }
    }
    val rotated=Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,matrix,true)
    val id=uuid()
    val file=photo(id)
    try {
        file.outputStream().use { check(rotated.compress(Bitmap.CompressFormat.JPEG,87,it)) }
        return id
    } catch(e:Exception) { file.delete();throw e }
    finally { bitmap.recycle(); if(rotated!==bitmap) rotated.recycle() }
}

@Composable fun PhotoEditor(photos:List<String>,label:String,change:(List<String>)->Unit) {
    val context=LocalContext.current
    var camera by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    fun add(uris:List<Uri>,temp:File?=null) {
        busy=true
        scope.launch {
            try {
                val ids=withContext(Dispatchers.IO) {
                    uris.take(3-photos.size).mapNotNull { runCatching { context.importJpeg(it) }.getOrNull() }
                }
                change(ArrayList(photos+ids))
                if(ids.size<minOf(uris.size,3-photos.size)) context.tell("有照片读取失败，请重试")
                else if(ids.size<uris.size) context.tell("本次最多保存 3 张照片")
            } finally { temp?.delete();busy=false }
        }
    }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if(it) camera=true else context.tell("请允许使用相机，或从相册选择")
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(3)) { if(it.isNotEmpty()) add(it) }
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Title(label); Caption("${photos.size} / 3") }
    Photos(photos) { id ->
        if(!busy) { change(ArrayList(photos-id)); context.photo(id).delete() }
    }
    if(photos.size<3) Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick={permission.launch(Manifest.permission.CAMERA)},Modifier.weight(1f),enabled=!busy) {
            Glyph(Symbol.CAMERA,sizeDp=18);Text("  拍照")
        }
        OutlinedButton(onClick={ picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            Modifier.weight(1f),enabled=!busy) { Glyph(Symbol.PHOTO,sizeDp=18);Text("  相册") }
    }
    if(busy) Dialog(onDismissRequest={}) { CircularProgressIndicator() }
    if(camera) Capture({camera=false}) { file ->
        camera=false
        add(listOf(Uri.fromFile(file)),file)
    }
}

@Composable private fun Capture(close:()->Unit,receive:(File)->Unit) {
    val ctx=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val executor=ContextCompat.getMainExecutor(ctx)
    val preview=remember { PreviewView(ctx).apply {implementationMode=PreviewView.ImplementationMode.COMPATIBLE} }
    val capture=remember { ImageCapture.Builder().build() }
    var ready by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(owner) {
        val future=ProcessCameraProvider.getInstance(ctx)
        var provider:ProcessCameraProvider?=null
        var disposed=false
        future.addListener({
            if(!disposed) try {
                val p=future.get()
                provider=p
                val view=Preview.Builder().build().apply { setSurfaceProvider(preview.surfaceProvider) }
                val lens=if(p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                p.bindToLifecycle(owner,lens,view,capture)
                ready=true
            } catch(_:Exception) { failed=true }
        },executor)
        onDispose {disposed=true;provider?.unbindAll()}
    }
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(factory={preview},modifier=Modifier.weight(1f).fillMaxWidth())
            if(failed) Text("相机不可用，请返回选择相册",color=Color.White)
            Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment=Alignment.CenterVertically) {
                TextButton(onClick=close) {Text("返回",color=Color.White)}
                Button(enabled=ready, onClick={
                    ready=false
                    val file=File.createTempFile("capture",".jpg",ctx.cacheDir)
                    capture.targetRotation=preview.display?.rotation ?: android.view.Surface.ROTATION_0
                    capture.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(),executor,
                        object:ImageCapture.OnImageSavedCallback {
                            override fun onImageSaved(output:ImageCapture.OutputFileResults) {receive(file)}
                            override fun onError(exception:ImageCaptureException) {file.delete();ready=true;ctx.tell("拍照失败，请重试")}
                        })
                }, modifier=Modifier.weight(1f)) {Text("拍摄照片")}
            }
        }
    }
}

@Composable fun Photos(photos:List<String>,remove:((String)->Unit)?=null) {
    if(photos.isEmpty()) return
    var full by remember { mutableStateOf<String?>(null) }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        photos.forEach { id ->
            Box(Modifier.size(82.dp).clip(RoundedCornerShape(14.dp)).background(Paper).clickable {full=id}) {
                Photo(id,false)
                if(remove!=null) Box(Modifier.align(Alignment.TopEnd).size(30.dp).background(Ink.copy(alpha=.82f),CircleShape)
                    .clickable(onClickLabel="删除照片") {remove(id)},contentAlignment=Alignment.Center) {Title("×",17,Color.White)}
            }
        }
    }
    full?.let { id -> Dialog(onDismissRequest={full=null},properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Box(Modifier.fillMaxSize().background(Color.Black).clickable {full=null}) {Photo(id,true)}
    } }
}

@Composable private fun Photo(id:String,full:Boolean) {
    val ctx=LocalContext.current
    val image by produceState<Bitmap?>(null,id,full) {
        value=withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(ctx.photo(id).path,BitmapFactory.Options().apply { inSampleSize=if(full) 1 else 4 })
        }
    }
    image?.let { Image(it.asImageBitmap(),"现场照片",Modifier.fillMaxSize(),contentScale=if(full) ContentScale.Fit else ContentScale.Crop) }
}
