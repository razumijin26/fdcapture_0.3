package com.arrivaldesk.capture

import android.Manifest
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

class CaptureActivity : ComponentActivity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val uiExecutor by lazy { ContextCompat.getMainExecutor(this) }
    private val mrzWorker = Executors.newSingleThreadExecutor()
    private val codeWorker = Executors.newSingleThreadExecutor()
    private val portraitWorker = Executors.newSingleThreadExecutor()
    private val mrzBusy = AtomicBoolean(false)
    private val gridPending = AtomicBoolean(false)
    private val codeBusy = AtomicBoolean(false)
    private val portraitBusy = AtomicBoolean(false)
    private val metrics = ScanMetrics()
    private val qualityMetrics=QualityMetrics()
    private val auxWorker=Executors.newSingleThreadExecutor()
    private val auxBusy=AtomicBoolean(false)
    private val commandPending=AtomicBoolean(false)
    private val pendingCrop=AtomicReference<Pair<Int,Bitmap>?>(null)
    @Volatile private var remote:LocalPreviewServer?=null
    @Volatile private var latestQuality=FrameQuality(0.0,0.0,0)
    @Volatile private var frameWidth=0
    @Volatile private var frameHeight=0
    @Volatile private var lastQualityAt=0L
    private var lastPreviewAt=0L
    private var lastCropAt=0L
    private var lastCropOfferAt=0L
    private var lowSharpnessFrames=0
    private var focusX=.5f
    private var focusY=.5f
    private var assistEnabled=false
    private lateinit var tuning:CameraTuning
    private lateinit var cameraPanel:LinearLayout
    private lateinit var focusLabel:TextView
    private lateinit var qualityLabel:TextView
    private lateinit var connectionLabel:TextView
    private lateinit var connectButton:Button
    private lateinit var zoomSeek:SeekBar
    private lateinit var evSeek:SeekBar
    private lateinit var manualSeek:SeekBar
    private lateinit var zoomLabel:TextView
    private lateinit var evLabel:TextView
    private lateinit var lensLabel:TextView
    private lateinit var torchButton:Button
    private lateinit var formatSpinner:Spinner
    private lateinit var engineSpinner:Spinner
    private lateinit var assistCheck:CheckBox
    private val formats=listOf("Auto","TD3","TD2","TD1","Barcode","Portrait")
    private val engineOptions=listOf("Adaptive","Grid","Grid flat","OCR-B","ML Kit")
    private var controlUpdating=false
    private val handler=Handler(Looper.getMainLooper())
    private val uiTick=object:Runnable{
        override fun run(){
            if(disposed)return
            updateRemoteState()
            handler.postDelayed(this,500)
        }
    }
    private val exportQuality=registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")){uri->
        if(uri!=null)runCatching{contentResolver.openOutputStream(uri)?.use{it.write(qualityMetrics.csv().toByteArray())}}
    }
    private val ocrb by lazy { OcrbEngine(applicationContext) }
    private val faceClient by lazy { FaceDetection.getClient(FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
        .setMinFaceSize(.12f).build()) }
    @Volatile private var selectedEngine = "Adaptive"
    @Volatile private var preferredEngine = ""
    @Volatile private var attempts = 0
    @Volatile private var portraitReady = false
    private var lastCodeFrame = 0L
    private var lastPortraitFrame = 0L
    private var codeAttempts = 0
    private lateinit var portraitView: ImageView
    private lateinit var portraitLabel: TextView
    private val exportMetrics = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if(uri!=null) runCatching { contentResolver.openOutputStream(uri)?.use { it.write(metrics.csv().toByteArray()) } }
    }
    private val generation = AtomicInteger(0)
    private val barcodeClient by lazy { BarcodeScanning.getClient() }
    private val textClient by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    @Volatile private var enabled = false
    @Volatile private var gridReady = false
    @Volatile private var hint = "Auto"
    @Volatile private var awaitingReview = false
    @Volatile private var cameraReady = false
    @Volatile private var disposed = false
    private var previous = ""
    private var repeated = 0
        private val seenBarcodes = mutableSetOf<String>()
    private var candidate: Mrz.Result? = null
    private var barcodeCount = 0
    private lateinit var preview: PreviewView
    private lateinit var guide: GuideView
    private lateinit var status: TextView
    private lateinit var details: TextView
    private lateinit var barcodeText: TextView
    private lateinit var mrzText: EditText
    private lateinit var start: Button
    private lateinit var approve: Button
    private lateinit var grid: WebView
    private var bindingCamera = false
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) bindCamera() else status.text = "Camera permission denied. Allow Camera in Android Settings to test."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Avoid saving any text from the session in automatic view-state restoration.
        buildUi()
        prepareGrid()
        handler.post(uiTick)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) bindCamera()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun dp(n: Int) = (resources.displayMetrics.density*n).roundToInt()
    private fun label(text: String, size: Float=14f) = TextView(this).apply { this.text=text;textSize=size;setTextColor(Color.rgb(32,49,43));setTextIsSelectable(false) }
    private fun button(text: String, click: ()->Unit)=Button(this).apply { this.text=text;isAllCaps=false;setOnClickListener { click() } }
    private fun buildUi() {
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(8),dp(6),dp(8),dp(6));setBackgroundColor(Color.rgb(242,246,244));isSaveEnabled=false }
        val header=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL }
        header.addView(label("Arrival Desk Capture  0.3",18f).apply { setTypeface(null,android.graphics.Typeface.BOLD) },LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
        header.addView(label("CAMERA LAB · TEST DOCUMENTS",12f))
        root.addView(header)
        val body=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        val frame=FrameLayout(this).apply { setBackgroundColor(Color.rgb(22,34,39)) }
        preview=PreviewView(this).apply { scaleType=PreviewView.ScaleType.FILL_CENTER; implementationMode=PreviewView.ImplementationMode.COMPATIBLE }
        guide=GuideView(this)
        tuning=CameraTuning(preview,uiExecutor){syncCameraControls();updateRemoteState()}
        guide.setOnTouchListener{v,event->
            when(event.actionMasked){
                MotionEvent.ACTION_DOWN->true
                MotionEvent.ACTION_UP->{
                    if(v.width>0&&v.height>0){
                        focusX=(event.x/v.width).coerceIn(0f,1f);focusY=(event.y/v.height).coerceIn(0f,1f)
                        tuning.focus(focusX,focusY,tuning.mode=="Locked")
                        guide.markFocus(focusX,focusY)
                    }
                    v.performClick();true
                }
                else->true
            }
        }
        guide.setOnClickListener{}
        frame.addView(preview,FrameLayout.LayoutParams(-1,-1))
        frame.addView(guide,FrameLayout.LayoutParams(-1,-1))
        body.addView(frame,LinearLayout.LayoutParams(0,-1,1.5f).apply{setMargins(0,dp(5),dp(8),0)})
        val scroll=ScrollView(this).apply { isFillViewport=true;isSaveEnabled=false }
        val side=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(8),dp(5),dp(8),dp(5));setBackgroundColor(Color.WHITE);isSaveEnabled=false }
        val format=Spinner(this);formatSpinner=format
        val options=formats
        format.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,options)
        format.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{
            override fun onNothingSelected(parent:AdapterView<*>?){}
            override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long){
                val selected=options[position];if(hint==selected)return
                hint=selected;guide.format=selected;resetDocument(true)
            }
        }
        side.addView(format)
        val engines=Spinner(this);engineSpinner=engines
        engines.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,engineOptions)
        engines.onItemSelectedListener=object:AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent:AdapterView<*>?) {}
            override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long) {
                val choice=engineOptions[position]
                if(choice!=selectedEngine){selectedEngine=choice;resetDocument(false)}
            }
        }
        side.addView(engines)
        val controls=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        start=button("Start") { if(enabled) stopScan() else startScan() }
        controls.addView(start,LinearLayout.LayoutParams(0,-2,1f))
        controls.addView(button("Next") { resetDocument(true) },LinearLayout.LayoutParams(0,-2,1f))
        side.addView(controls)
        connectionLabel=label("PC preview off",12f)
        connectButton=button("Connect PC"){showConnection()}
        side.addView(connectButton);side.addView(connectionLabel)
        cameraPanel=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;visibility=View.GONE}
        val cameraToggle=button("Camera controls ▾"){cameraPanel.visibility=if(cameraPanel.visibility==View.VISIBLE)View.GONE else View.VISIBLE}
        side.addView(cameraToggle)
        buildCameraControls(cameraPanel)
        side.addView(cameraPanel)
        status=label("Waiting for camera…",14f)
        details=label("Grid initializing · no images saved",12f)
        qualityLabel=label("Quality: waiting for frame",12f)
        side.addView(status);side.addView(details);side.addView(qualityLabel)
        side.addView(label("MRZ review",15f).apply { setTypeface(null,android.graphics.Typeface.BOLD) })
        mrzText=EditText(this).apply { textSize=13f;typeface=android.graphics.Typeface.MONOSPACE;setLines(3);isSaveEnabled=false;importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO;inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;setHint("Validated candidate appears here");setSingleLine(false) }
        side.addView(mrzText,LinearLayout.LayoutParams(-1,-2))
        approve=button("Confirm reviewed MRZ") { confirm() }.apply { isEnabled=false }
        side.addView(approve)
        side.addView(label("Barcode results",15f).apply { setTypeface(null,android.graphics.Typeface.BOLD) })
        barcodeText=label("No codes registered",13f)
        side.addView(barcodeText)
        portraitLabel=label("Portrait capture · choose Portrait mode",13f)
        portraitView=ImageView(this).apply { adjustViewBounds=true;scaleType=ImageView.ScaleType.FIT_CENTER;visibility=View.GONE }
        side.addView(portraitLabel)
        side.addView(portraitView,LinearLayout.LayoutParams(-1,dp(150)))
        side.addView(button("Export performance CSV") { exportMetrics.launch("scanner_metrics_v03.csv") })
        side.addView(button("Export camera quality CSV"){exportQuality.launch("camera_quality_v03.csv")})
        side.addView(button("Clear session") { resetDocument(true) })
        side.addView(label("QR / PDF417 / barcodes · review MRZ and portrait. Metrics never contain document data.",12f))
        scroll.addView(side);body.addView(scroll,LinearLayout.LayoutParams(0,-1,1f))
        root.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        grid=WebView(this).apply { alpha=0f;isSaveEnabled=false;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        root.addView(grid,LinearLayout.LayoutParams(1,1))
        setContentView(root)
        // Respect Android 15+ edge-to-edge insets.
        root.setOnApplyWindowInsetsListener { v,insets ->
            val i=insets.systemWindowInsetLeft;val j=insets.systemWindowInsetTop
            v.setPadding(dp(8)+i,dp(6)+j,dp(8)+insets.systemWindowInsetRight,dp(6)+insets.systemWindowInsetBottom)
            insets
        }
        root.requestApplyInsets()
        syncCameraControls()
    }

    @Suppress("SetJavaScriptEnabled")
    private fun prepareGrid() {
        grid.settings.apply {
            javaScriptEnabled=true
            domStorageEnabled=false
            allowFileAccess=false
            allowContentAccess=false
            blockNetworkLoads=true
            javaScriptCanOpenWindowsAutomatically=false
            setSupportMultipleWindows(false)
        }
        grid.webViewClient=object:WebViewClient(){
            override fun shouldOverrideUrlLoading(view:WebView?,request:WebResourceRequest?)=true
            override fun onPageFinished(view:WebView?,url:String?) {
                if(url=="file:///android_asset/grid.html"){
                    view?.evaluateJavascript("typeof readGridBase64 === 'function'") { ready ->
                        gridReady=ready=="true"
                        if(!disposed) details.text=if(gridReady)"Grid ready · bundled recognition" else "Grid unavailable · native OCR fallback"
                    }
                }
            }
        }
        grid.loadUrl("file:///android_asset/grid.html")
    }

    private fun bindCamera() {
        if(disposed||bindingCamera||cameraReady)return
        bindingCamera=true
        val future=ProcessCameraProvider.getInstance(this)
        future.addListener({
            if(disposed)return@addListener
            try {
                provider=future.get()
                preview.doOnLayout {
                    if(disposed)return@doOnLayout
                    try{
                        val viewPort=preview.viewPort ?: error("Camera view not measured")
                        val p=Preview.Builder().build().also{it.setSurfaceProvider(preview.surfaceProvider)}
                        val a=ImageAnalysis.Builder()
                            .setTargetResolution(Size(1920,1080))
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                            .build()
                        a.setAnalyzer(executor,::analyze)
                        val group=UseCaseGroup.Builder().addUseCase(p).addUseCase(a).setViewPort(viewPort).build()
                        provider?.unbindAll()
                        val camera=provider?.bindToLifecycle(this,CameraSelector.DEFAULT_BACK_CAMERA,group) ?: error("Camera bind failed")
                        tuning.attach(camera)
                        analysis=a;cameraReady=true;bindingCamera=false
                        status.text="Rear camera ready. Tap Start."
                    }catch(e:Exception){bindingCamera=false;status.text="Rear camera failed: "+e.javaClass.simpleName}
                }
            }catch(e:Exception){bindingCamera=false;status.text="Camera initialization failed: "+e.javaClass.simpleName}
        },uiExecutor)
    }

    private fun startScan(){
        if(!cameraReady){
            if(ContextCompat.checkSelfPermission(this,Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)cameraPermission.launch(Manifest.permission.CAMERA)
            else bindCamera()
            return
        }
        enabled=true;generation.incrementAndGet();start.text="Pause";status.text="Scanning… align the document."
        lowSharpnessFrames=0
        if(tuning.mode=="Continuous"){focusX=.5f;focusY=.5f;tuning.focus(focusX,focusY)}
        updateRemoteState()
    }
    private fun stopScan(){
        enabled=false;generation.incrementAndGet();previous="";repeated=0;preferredEngine="";attempts=0;start.text="Start";status.text="Paused"
        pendingCrop.set(null);remote?.clearCrop();updateRemoteState()
    }
    private fun resetDocument(clearBarcodes:Boolean){
        generation.incrementAndGet();candidate=null;awaitingReview=false;previous="";repeated=0
        pendingCrop.set(null);remote?.clearFrames();lowSharpnessFrames=0
        preferredEngine="";attempts=0;portraitReady=false;portraitView.setImageDrawable(null);portraitView.visibility=View.GONE;portraitLabel.text="Portrait capture · choose Portrait mode"
        guide.ready=false;mrzText.text.clear();approve.isEnabled=false
        if(clearBarcodes){seenBarcodes.clear();barcodeCount=0;barcodeText.text="No codes registered"}
        status.text=if(enabled)"Ready for next document" else "Paused · tap Start"
        updateRemoteState()
    }
    private fun confirm(){
        val parsed=Mrz.parse(mrzText.text.toString())
        if(!parsed.valid){status.text="Edited MRZ does not pass validation. Check every character.";return}
        if(candidate==null)return
        approve.isEnabled=false;status.text="Confirmed locally. Remove document and tap Next."
    }

    private fun active(epoch:Int)=enabled&&!disposed&&epoch==generation.get()

    private fun displayBitmap(image:ImageProxy):Bitmap {
        val b=image.toBitmap()
        val rect=image.cropRect
        val l=rect.left.coerceIn(0,b.width-1);val t=rect.top.coerceIn(0,b.height-1)
        val r=rect.right.coerceIn(l+1,b.width);val bottom=rect.bottom.coerceIn(t+1,b.height)
        val crop=Bitmap.createBitmap(b,l,t,r-l,bottom-t)
        val rotation=image.imageInfo.rotationDegrees
        return if(rotation==0)crop else Bitmap.createBitmap(crop,0,0,crop.width,crop.height,Matrix().apply{postRotate(rotation.toFloat())},true)
    }
    private fun analyze(image:ImageProxy) {
        val now=SystemClock.elapsedRealtime()
        if(disposed){image.close();return}
        val epoch=generation.get();val format=hint
        val doMrz=enabled&&format!="Barcode"&&format!="Portrait"&&!awaitingReview&&mrzBusy.compareAndSet(false,true)
        val doCode=enabled&&(format=="Auto"||format=="Barcode")&&now-lastCodeFrame>=180&&codeBusy.compareAndSet(false,true)
        val doPortrait=enabled&&format=="Portrait"&&!portraitReady&&now-lastPortraitFrame>=160&&portraitBusy.compareAndSet(false,true)
        val server=remote
        val wantFrame=server?.connected==true&&now-lastPreviewAt>=125
        val wantQuality=(enabled||server?.connected==true)&&now-lastQualityAt>=350
        val doAux=(wantFrame||wantQuality)&&auxBusy.compareAndSet(false,true)
        if(!doMrz&&!doCode&&!doPortrait&&!doAux){image.close();return}
        if(doCode)lastCodeFrame=now
        if(doPortrait)lastPortraitFrame=now
        if(doAux&&wantFrame)lastPreviewAt=now
        if(doAux&&wantQuality)lastQualityAt=now
        val bitmap=try{displayBitmap(image)}catch(_:Exception){
            if(doMrz)mrzBusy.set(false);if(doCode)codeBusy.set(false);if(doPortrait)portraitBusy.set(false);if(doAux)auxBusy.set(false)
            return
        }finally{image.close()}
        frameWidth=bitmap.width;frameHeight=bitmap.height
        if(doMrz)try{mrzWorker.execute{
            try{if(active(epoch))runMrz(bitmap,format,epoch,now)}finally{mrzBusy.set(false)}
        }}catch(_:java.util.concurrent.RejectedExecutionException){mrzBusy.set(false)}
        if(doCode)try{codeWorker.execute{
            try{if(active(epoch))runBarcode(bitmap,format,epoch)}finally{codeBusy.set(false)}
        }}catch(_:java.util.concurrent.RejectedExecutionException){codeBusy.set(false)}
        if(doPortrait)try{portraitWorker.execute{
            try{if(active(epoch))runPortrait(bitmap,epoch)}finally{portraitBusy.set(false)}
        }}catch(_:java.util.concurrent.RejectedExecutionException){portraitBusy.set(false)}
        // One independent, lossy JPEG/quality lane. Recognition never waits for a PC or socket.
        if(doAux)try{auxWorker.execute{
            try{
                if(wantQuality&&!disposed&&epoch==generation.get()){
                    val q=FrameQuality.fromBitmap(bitmap,format)
                    uiExecutor.execute{
                        if(!disposed&&epoch==generation.get()){
                            latestQuality=q
                            qualityMetrics.record(format,bitmap.width,bitmap.height,q,tuning.mode,tuning.zoom,tuning.exposure)
                            qualityLabel.text="Sharpness ${q.sharpness.roundToInt()} · Light ${q.brightness.roundToInt()} · Contrast ${q.contrast}"
                            maybeRefocus(q)
                        }
                    }
                }
                if(wantFrame&&server!=null&&remote===server&&server.connected&&epoch==generation.get()){
                    val (jpeg,w,h)=jpeg(bitmap,960,76)
                    if(remote===server&&epoch==generation.get())server.updateFrame(jpeg,w,h)
                    val cp=pendingCrop.getAndSet(null)
                    if(cp!=null&&cp.first==epoch&&enabled&&now-lastCropAt>=250){
                        lastCropAt=now;val (bytes,cw,ch)=jpeg(cp.second,1200,85)
                        if(remote===server&&epoch==generation.get())server.updateFrame(bytes,cw,ch,true)
                    }
                }
            }catch(_:Exception){}finally{auxBusy.set(false)}
        }}catch(_:java.util.concurrent.RejectedExecutionException){auxBusy.set(false)}
    }
    private fun jpeg(bitmap:Bitmap,maxEdge:Int,quality:Int):Triple<ByteArray,Int,Int>{
        val scale=minOf(1f,maxEdge.toFloat()/maxOf(bitmap.width,bitmap.height))
        val w=(bitmap.width*scale).roundToInt().coerceAtLeast(1);val h=(bitmap.height*scale).roundToInt().coerceAtLeast(1)
        val b=if(w==bitmap.width&&h==bitmap.height)bitmap else Bitmap.createScaledBitmap(bitmap,w,h,true)
        val out=ByteArrayOutputStream();b.compress(Bitmap.CompressFormat.JPEG,quality,out)
        return Triple(out.toByteArray(),w,h)
    }
    private fun maybeRefocus(q:FrameQuality){
        if(!assistEnabled||!enabled||awaitingReview||portraitReady||tuning.mode!="Continuous"){
            lowSharpnessFrames=0;return
        }
        // Conservative optional assist; contrast-dependent sharpness is diagnostic, not an OCR gate.
        val soft=q.sharpness<45&&q.contrast>=25&&q.brightness in 30.0..235.0
        lowSharpnessFrames=if(soft)lowSharpnessFrames+1 else 0
        if(lowSharpnessFrames>=3&&SystemClock.elapsedRealtime()-tuning.lastFocusMs>=4500){
            lowSharpnessFrames=0;tuning.focus(focusX,focusY)
        }
    }
    private fun runMrz(bitmap:Bitmap,format:String,epoch:Int,frameStart:Long){
        val r=GuideSpec.rect(bitmap.width,bitmap.height,format)
        val x=r.left.roundToInt().coerceIn(0,bitmap.width-1)
        val y=r.top.roundToInt().coerceIn(0,bitmap.height-1)
        val w=r.width().roundToInt().coerceIn(1,bitmap.width-x)
        val h=r.height().roundToInt().coerceIn(1,bitmap.height-y)
        val crop=Bitmap.createBitmap(bitmap,x,y,w,h)
        val order=if(gridReady)listOf("Grid flat","Grid","OCR-B","ML Kit") else listOf("OCR-B","ML Kit")
        // Adaptive chooses one reader per frame, rather than blocking on all readers.
        val engine=if(selectedEngine!="Adaptive")selectedEngine else preferredEngine.ifEmpty{order[attempts%order.size]}
        val started=SystemClock.elapsedRealtime()
        if(remote?.connected==true&&active(epoch)&&SystemClock.elapsedRealtime()-lastCropOfferAt>=200){
            lastCropOfferAt=SystemClock.elapsedRealtime();pendingCrop.set(epoch to crop)
        }
        val attempt=runCatching {
            when(engine){
                "Grid","Grid flat" -> readGrid(crop,format,engine=="Grid flat")?.let{g ->
                    MrzDiagnostics.grid(g.optString("raw"),format,g.optDouble("penalty",1.0))
                } ?: MrzAttempt(null,"grid_unavailable")
                "OCR-B" -> MrzDiagnostics.text(ocrb.read(crop),format)
                else -> MrzDiagnostics.text(Tasks.await(textClient.process(InputImage.fromBitmap(crop,0))).text,format)
            }
        }.getOrElse{MrzAttempt(null,"engine_error")}
        val best=attempt.result
        val elapsed=SystemClock.elapsedRealtime()-started
        metrics.record(format,engine,elapsed,best!=null,attempt.reason)
        // Publish before releasing the lane so repeated candidates use fresh frame results, in order.
        val done=CountDownLatch(1)
        uiExecutor.execute{
            try {
                if(!active(epoch)||awaitingReview)return@execute
                details.text="$engine · ${elapsed} ms · ${attempt.reason.replace('_',' ')} · frame ${SystemClock.elapsedRealtime()-frameStart} ms"
                if(best==null){
                    preferredEngine="";attempts++;previous="";repeated=0;guide.ready=false
                    status.text="Align all characters. Trying next reader…";return@execute
                }
                preferredEngine=engine
                repeated=if(previous==best.raw)repeated+1 else 1;previous=best.raw
                status.text="Checksum pass $repeated/2 · $engine"
                if(repeated>=2){
                    candidate=best;awaitingReview=true;guide.ready=true;mrzText.setText(best.raw);approve.isEnabled=true
                    status.text="Candidate ready · ${best.format}. Verify every character."
                }
            }finally{done.countDown()}
        }
        done.await(1,TimeUnit.SECONDS)
    }
    private fun runBarcode(bitmap:Bitmap,format:String,epoch:Int){
        val started=SystemClock.elapsedRealtime()
        val found=runCatching{Tasks.await(barcodeClient.process(InputImage.fromBitmap(bitmap,0)))}.getOrDefault(emptyList())
        metrics.record(format,"ML Kit codes",SystemClock.elapsedRealtime()-started,found.isNotEmpty())
        if(!active(epoch))return
        if(found.isNotEmpty()){
            uiExecutor.execute{if(active(epoch))found.forEach(::registerBarcode)}
            return
        }
        // Secondary decoder only on periodic misses. Never stalls the independent MRZ lane.
        if(codeAttempts++%2!=0)return
        val t=SystemClock.elapsedRealtime()
        val alt=runCatching{ZxingEngine.read(bitmap)}.getOrNull()
        metrics.record(format,"ZXing",SystemClock.elapsedRealtime()-t,alt!=null)
        if(alt!=null) uiExecutor.execute{if(active(epoch))registerCode(alt.format,alt.raw)}
    }
    private fun runPortrait(bitmap:Bitmap,epoch:Int){
        val started=SystemClock.elapsedRealtime()
        val faces=runCatching{Tasks.await(faceClient.process(InputImage.fromBitmap(bitmap,0)))}.getOrDefault(emptyList())
        // This detects a face-shaped region only. No biometric identification or matching.
        val photo=if(faces.size==1)PortraitCrop.crop(bitmap,faces.single().boundingBox) else null
        metrics.record("Portrait","ML Kit face crop",SystemClock.elapsedRealtime()-started,photo!=null)
        uiExecutor.execute{
            if(!active(epoch)||portraitReady)return@execute
            if(photo==null){status.text="Center one printed portrait, move closer and avoid clipping.";return@execute}
            portraitReady=true;guide.ready=true;portraitView.setImageBitmap(photo);portraitView.visibility=View.VISIBLE
            portraitLabel.text="Portrait candidate · inspect crop";status.text="Portrait captured. Tap Next to retake."
        }
    }

    /** Local asset JS only. Gray raster sent through evaluateJavascript; no network or image files. */
    private fun readGrid(bitmap:Bitmap,format:String,flat:Boolean):JSONObject?{
        if(!gridReady||disposed||!gridPending.compareAndSet(false,true))return null
        val scale=minOf(1.0,1100.0/bitmap.width, kotlin.math.sqrt(390000.0/(bitmap.width.toDouble()*bitmap.height)))
        val w=(bitmap.width*scale).roundToInt().coerceAtLeast(1);val h=(bitmap.height*scale).roundToInt().coerceAtLeast(1)
        val b=if(w==bitmap.width&&h==bitmap.height)bitmap else Bitmap.createScaledBitmap(bitmap,w,h,true)
        val pixels=IntArray(w*h);b.getPixels(pixels,0,w,0,0,w,h)
        val grey=ByteArray(w*h){i->val p=pixels[i];(((p shr 16 and 255)*77+(p shr 8 and 255)*150+(p and 255)*29) shr 8).toByte()}
        val data=Base64.encodeToString(grey,Base64.NO_WRAP)
        val latch=CountDownLatch(1)
        val ref=java.util.concurrent.atomic.AtomicReference<JSONObject?>()
        val f=if(format=="Auto")"auto" else format
        uiExecutor.execute{
            if(disposed||!enabled){gridPending.set(false);latch.countDown();return@execute}
            grid.evaluateJavascript("readGridBase64('$data',$w,$h,'$f',$flat)"){json->
                ref.set(runCatching{JSONObject(json)}.getOrNull());gridPending.set(false);latch.countDown()
            }
        }
        return if(latch.await(1800,TimeUnit.MILLISECONDS))ref.get() else null
    }
    private fun buildCameraControls(panel:LinearLayout){
        focusLabel=label("Waiting for camera",12f)
        panel.addView(focusLabel)
        val actions=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
        actions.addView(button("Refocus"){tuning.focus(focusX,focusY);guide.markFocus(focusX,focusY)},LinearLayout.LayoutParams(0,-2,1f))
        actions.addView(button("Lock"){tuning.focus(focusX,focusY,true);guide.markFocus(focusX,focusY)},LinearLayout.LayoutParams(0,-2,1f))
        actions.addView(button("Auto"){tuning.continuous()},LinearLayout.LayoutParams(0,-2,1f))
        panel.addView(actions)
        fun slider(labelView:TextView,max:Int,onValue:(Int)->Unit,onEnd:(Int)->Unit):SeekBar{
            panel.addView(labelView)
            return SeekBar(this).apply{
                this.max=max
                setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
                    override fun onStartTrackingTouch(seekBar:SeekBar){}
                    override fun onProgressChanged(seekBar:SeekBar,p:Int,fromUser:Boolean){if(fromUser&&!controlUpdating)onValue(p)}
                    override fun onStopTrackingTouch(seekBar:SeekBar){if(!controlUpdating)onEnd(seekBar.progress)}
                })
                panel.addView(this)
            }
        }
        zoomLabel=label("Zoom",12f)
        fun ratio(p:Int)=tuning.minZoom+(tuning.maxZoom-tuning.minZoom)*p/100f
        zoomSeek=slider(zoomLabel,100,{zoomLabel.text="Zoom ${"%.2f".format(java.util.Locale.ROOT,ratio(it))}×"},{tuning.zoom(ratio(it))})
        evLabel=label("Exposure",12f)
        evSeek=slider(evLabel,1,{evLabel.text="Exposure ${"%.2f".format(java.util.Locale.ROOT,(it+tuning.exposureMin)*tuning.exposureStep)} EV"},{tuning.ev(it+tuning.exposureMin)})
        lensLabel=label("Manual focus distance · far to near",12f)
        manualSeek=slider(lensLabel,100,{lensLabel.text="Manual lens · $it% near"},{tuning.manual(it/100f)})
        torchButton=button("Flashlight"){tuning.torch(!tuning.torch)}
        panel.addView(torchButton)
        assistCheck=CheckBox(this).apply{
            text="Auto-refocus assist (experimental)";isChecked=assistEnabled
            setOnCheckedChangeListener{_,checked->assistEnabled=checked;lowSharpnessFrames=0;updateRemoteState()}
        }
        panel.addView(assistCheck)
    }
    private fun syncCameraControls(){
        if(!::focusLabel.isInitialized||disposed)return
        controlUpdating=true
        try{
            focusLabel.text="${tuning.mode} · ${tuning.outcome}"
            zoomSeek.isEnabled=tuning.ready&&tuning.maxZoom>tuning.minZoom
            zoomSeek.progress=if(tuning.maxZoom>tuning.minZoom)(((tuning.zoom-tuning.minZoom)/(tuning.maxZoom-tuning.minZoom))*100).roundToInt().coerceIn(0,100)else 0
            zoomLabel.text="Zoom ${"%.2f".format(java.util.Locale.ROOT,tuning.zoom)}×"
            evSeek.max=(tuning.exposureMax-tuning.exposureMin).coerceAtLeast(1)
            evSeek.progress=(tuning.exposure-tuning.exposureMin).coerceIn(0,evSeek.max)
            evSeek.isEnabled=tuning.ready&&tuning.exposureMax>tuning.exposureMin
            evLabel.text="Exposure ${"%.2f".format(java.util.Locale.ROOT,tuning.exposure*tuning.exposureStep)} EV"
            manualSeek.isEnabled=tuning.manualSupported
            manualSeek.progress=(tuning.manualFraction*100).roundToInt()
            lensLabel.text=if(tuning.manualSupported)"Manual lens · ${manualSeek.progress}% near (move slider to enable)"else"Manual focus unavailable on this camera"
            torchButton.isEnabled=tuning.torchSupported;torchButton.text=if(tuning.torch)"Flashlight on"else"Flashlight off"
        }finally{controlUpdating=false}
    }
    private fun localAddresses():List<Pair<String,Inet4Address>> = runCatching {
        java.util.Collections.list(NetworkInterface.getNetworkInterfaces()).flatMap{n->
            if(!n.isUp||n.isLoopback||n.name.startsWith("tun")||n.name.startsWith("rmnet"))emptyList()
            else java.util.Collections.list(n.inetAddresses).filterIsInstance<Inet4Address>()
                .filter{it.isSiteLocalAddress&&!it.isLoopbackAddress}.map{n.name to it}
        }.distinctBy{it.second.hostAddress}
    }.getOrDefault(emptyList())
    private fun showConnection(){
        val existing=remote
        if(existing?.running==true){
            AlertDialog.Builder(this).setTitle("PC preview")
                .setMessage("Open on the PC:\n${existing.url}\n\nPairing code: ${existing.code}\n\n${if(existing.connected)"PC connected"else"Waiting for PC"}\nLab only: unencrypted local test connection. Use test documents, not guest IDs.")
                .setPositiveButton("Close dialog",null).setNegativeButton("Stop sharing"){_,_->stopConnection()}.show()
            return
        }
        stopConnection()
        val addresses=localAddresses()
        if(addresses.isEmpty()){
            AlertDialog.Builder(this).setTitle("No local address")
                .setMessage("Connect the phone and PC to an approved isolated Wi-Fi or USB tethering network, then try again. Do not bypass hotel network restrictions.")
                .setPositiveButton("OK",null).show();return
        }
        val labels=addresses.map{"${it.first} · ${it.second.hostAddress}"}.toTypedArray()
        var selection=0
        AlertDialog.Builder(this).setTitle("Start PC preview · test documents only")
            .setSingleChoiceItems(labels,0){_,which->selection=which}
            .setPositiveButton("Continue"){_,_->
                AlertDialog.Builder(this).setTitle("Allow camera sharing?")
                    .setMessage("The selected PC can see camera frames and adjust camera/scanner controls. This prototype uses unencrypted HTTP: use only an isolated authorized network and fictional/public specimen documents. Sharing ends in 30 minutes, after 2 minutes of inactivity following pairing, or as soon as this app leaves the foreground.")
                    .setPositiveButton("Start sharing"){_,_->startConnection(addresses[selection].second)}
                    .setNegativeButton("Cancel",null).show()
            }.setNegativeButton("Cancel",null).show()
    }
    private fun startConnection(address:Inet4Address){
        if(disposed)return
        try{
            fun asset(path:String,type:String)=type to assets.open(path).use{it.readBytes()}
            val routes=mapOf(
                "/" to asset("pc/index.html","text/html; charset=utf-8"),
                "/pc.js" to asset("pc/pc.js","text/javascript; charset=utf-8"),
                "/pc.css" to asset("pc/pc.css","text/css; charset=utf-8"))
            lateinit var instance:LocalPreviewServer
            // Bind a single selected private interface, not all network interfaces.
            instance=LocalPreviewServer(address,8787,routes,{cmd->
                if(remote!==instance||!instance.connected||!commandPending.compareAndSet(false,true))false
                else{
                    uiExecutor.execute{
                        try{if(remote===instance&&instance.connected&&!disposed)applyRemote(cmd)}
                        finally{commandPending.set(false)}
                    };true
                }
            })
            remote=instance;pendingCrop.set(null);lastPreviewAt=0L;lastCropAt=0L;instance.start()
            updateRemoteState();showConnection()
        }catch(_:Exception){
            stopConnection()
            AlertDialog.Builder(this).setTitle("Preview could not start")
                .setMessage("Check the selected network connection and that port 8787 is available. Try reconnecting the authorized network.").setPositiveButton("OK",null).show()
        }
    }
    private fun stopConnection(){
        val old=remote;remote=null;pendingCrop.set(null);old?.close()
        if(::connectionLabel.isInitialized){connectionLabel.text="PC preview off";connectButton.text="Connect PC"}
    }
    private fun applyRemote(cmd:RemoteCommand){
        when(cmd.name){
            "focus"->{focusX=cmd.x;focusY=cmd.y;tuning.focus(focusX,focusY,tuning.mode=="Locked");guide.markFocus(focusX,focusY)}
            "refocus"->{tuning.focus(focusX,focusY);guide.markFocus(focusX,focusY)}
            "lock"->{tuning.focus(focusX,focusY,true);guide.markFocus(focusX,focusY)}
            "auto"->tuning.continuous()
            "manual"->cmd.value.toFloatOrNull()?.let{tuning.manual(it)}
            "zoom"->cmd.value.toFloatOrNull()?.let{tuning.zoom(it)}
            "ev"->cmd.value.toFloatOrNull()?.let{tuning.ev(it.coerceIn(-1000f,1000f).roundToInt())}
            "torch"->tuning.torch(cmd.value=="on")
            "assist"->assistCheck.isChecked=cmd.value=="on"
            "scan"->if(cmd.value=="start"){if(!enabled)startScan()}else if(enabled)stopScan()
            "next"->resetDocument(true)
            "mode"->formats.indexOf(cmd.value).takeIf{it>=0}?.let{formatSpinner.setSelection(it)}
            "engine"->engineOptions.indexOf(cmd.value).takeIf{it>=0}?.let{engineSpinner.setSelection(it)}
            "disconnect"->stopConnection()
        }
        updateRemoteState()
    }
    private fun updateRemoteState(){
        if(disposed||!::connectionLabel.isInitialized||!::status.isInitialized)return
        val server=remote?:return
        if(!server.running){stopConnection();return}
        connectionLabel.text="${if(server.connected)"PC connected"else"PC waiting"} · ${server.url}\nCode: ${server.code}"
        connectButton.text="Manage PC preview"
        val w=frameWidth.coerceAtLeast(1);val h=frameHeight.coerceAtLeast(1)
        val r=GuideSpec.rect(w,h,hint)
        val q=latestQuality
        val j=JSONObject().apply{
            put("version","0.3.0");put("mode",hint);put("engine",selectedEngine);put("scanning",enabled);put("cameraReady",cameraReady)
            put("status",status.text.toString());put("details",details.text.toString());put("focusMode",tuning.mode);put("focusStatus",tuning.outcome)
            put("zoom",tuning.zoom.toDouble());put("zoomMin",tuning.minZoom.toDouble());put("zoomMax",tuning.maxZoom.toDouble())
            put("ev",tuning.exposure);put("evMin",tuning.exposureMin);put("evMax",tuning.exposureMax);put("evStep",tuning.exposureStep.toDouble())
            put("torch",tuning.torch);put("torchSupported",tuning.torchSupported);put("manualSupported",tuning.manualSupported)
            put("manualFraction",tuning.manualFraction.toDouble());put("assist",assistEnabled)
            put("sharpness",q.sharpness);put("brightness",q.brightness);put("contrast",q.contrast)
            put("width",frameWidth);put("height",frameHeight);put("guideReady",guide.ready)
            put("guide",org.json.JSONArray(listOf((r.left/w).toDouble(),(r.top/h).toDouble(),(r.width()/w).toDouble(),(r.height()/h).toDouble())))
        }
        server.updateState(j.toString())
    }

    private fun registerBarcode(b:Barcode){
        val raw=b.rawValue ?: return
        if(raw.isEmpty()||raw.length>8192)return
        val name=when(b.format){
            Barcode.FORMAT_QR_CODE->"QR"
            Barcode.FORMAT_PDF417->"PDF417"
            Barcode.FORMAT_CODE_128->"Code128"
            Barcode.FORMAT_CODE_39->"Code39"
            Barcode.FORMAT_DATA_MATRIX->"Data Matrix"
            Barcode.FORMAT_AZTEC->"Aztec"
            Barcode.FORMAT_EAN_13->"EAN13"
            Barcode.FORMAT_EAN_8->"EAN8"
            Barcode.FORMAT_UPC_A->"UPC-A"
            else->"Barcode ${b.format}"
        }
        registerCode(name,raw)
    }
    private fun registerCode(name:String,raw:String){
        if(raw.isEmpty()||raw.length>8192)return
        val key=name.uppercase().replace("_","").replace(" ","").replace("-","").removeSuffix("CODE")
        if(!seenBarcodes.add("$key\u0000$raw"))return
        barcodeCount++
        val old=if(barcodeCount==1) "" else barcodeText.text.toString()
        barcodeText.text=("${barcodeCount}: $name\n"+raw+"\n\n"+old).take(16000)
    }
    override fun onPause(){super.onPause();stopConnection();stopScan();resetDocument(true)}
    override fun onDestroy(){
        disposed=true;enabled=false;generation.incrementAndGet();handler.removeCallbacks(uiTick);stopConnection();auxWorker.shutdownNow();tuning.detach()
        analysis?.clearAnalyzer();provider?.unbindAll();executor.shutdownNow()
        // Shutdown after the in-flight operation has finished. Close native model on its owner lane.
        runCatching{mrzWorker.execute{runCatching{ocrb.close()};runCatching{textClient.close()}}}
        runCatching{codeWorker.execute{runCatching{barcodeClient.close()}}}
        runCatching{portraitWorker.execute{runCatching{faceClient.close()}}}
        mrzWorker.shutdown();codeWorker.shutdown();portraitWorker.shutdown()
        grid.destroy()
        super.onDestroy()
    }
}
