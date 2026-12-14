package com.p4z8n1vr.nve

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.WindowManager
import android.view.WindowInsets
import android.widget.*
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val workspace = Workspace(File("/storage/emulated/0/NVE-Android"))
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var panel: LinearLayout
    private lateinit var permission: Button
    private lateinit var refresh: Button
    private lateinit var run: Button
    private lateinit var oivLabel: TextView
    private lateinit var status: TextView
    private lateinit var rows: LinearLayout
    private lateinit var logView: TextView
    private lateinit var register: CheckBox
    private lateinit var raw: CheckBox
    private var busy = false
    private var selected: File? = null
    private var mapping: Mapping? = null
    private val green = Color.rgb(110, 215, 152)
    private val orange = Color.rgb(245, 177, 110)
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
    private fun label(text:String,size:Float=14f)=TextView(this).apply{this.text=text;textSize=size;setPadding(0,dp(5),0,dp(5))}
    private fun button(text:String,action:()->Unit)=Button(this).apply{this.text=text;setOnClickListener{action()}}
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        panel=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(16),dp(20),dp(16),dp(20))}
        setContentView(ScrollView(this).apply{
            addView(panel)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left,bars.top,bars.right,bars.bottom); insets
            }
        })
        panel.addView(label("NVE Android",28f));panel.addView(label("RPF patcher · Fuzzy / Legacy"));panel.addView(label(workspace.root.path,12f))
        permission=button("Grant all-files access"){requestAccess()};panel.addView(permission)
        refresh=button("Refresh files"){scan()};panel.addView(refresh)
        oivLabel=label("OIV: not found");panel.addView(oivLabel)
        status=label("Required archives",18f);panel.addView(status)
        rows=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL};panel.addView(rows)
        register=CheckBox(this).apply{text="Register exported DLCs in dlclist.xml";isChecked=true};panel.addView(register)
        raw=CheckBox(this).apply{text="Allow raw PC RSC7 import (experimental)";isChecked=false};panel.addView(raw)
        run=button("Extract OIV & patch RPFs"){startPatch()};panel.addView(run)
        logView=label("Place one .oiv in NVE-Android/ and original RPFs in input/. Output must be empty.",12f);logView.setTextIsSelectable(true);panel.addView(logView)
        scan()
    }
    override fun onResume(){super.onResume();if(::status.isInitialized&&!busy)scan()}
    private fun requestAccess(){try{startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,Uri.parse("package:$packageName")))}catch(_:Exception){startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))}}
    private fun controls(){val access=Environment.isExternalStorageManager();permission.isEnabled=!busy&&!access;permission.text=if(access)"All-files access granted" else "Grant all-files access";refresh.isEnabled=!busy&&access;register.isEnabled=!busy;raw.isEnabled=!busy
        val m=mapping;run.isEnabled=!busy&&access&&selected!=null&&m!=null&&runCatching{workspace.inputs(m).values.all{it.isFile&&it.canRead()}&&workspace.output.listFiles()?.isEmpty()==true}.getOrDefault(false)}
    private fun scan(){if(busy)return;rows.removeAllViews();selected=null;mapping=null
        if(!Environment.isExternalStorageManager()){status.text="Storage permission required";oivLabel.text="OIV: unavailable";controls();return}
        try{workspace.initialize();val files=workspace.installers();if(files.size!=1){oivLabel.text=if(files.isEmpty())"OIV: not found" else "Multiple OIV files: keep exactly one";status.text="Add one .oiv to NVE-Android/";controls();return}
            val file=files.single();val m=workspace.mapping(file);selected=file;mapping=m;oivLabel.text="OIV: ${file.name}"
            val inputs=workspace.inputs(m);val count=inputs.values.count{it.isFile&&it.canRead()};status.text="$count / ${inputs.size} required RPFs"
            for((path,f) in inputs){val ok=f.isFile&&f.canRead();rows.addView(label("${if(ok)"✓" else "○"} $path",13f).apply{setTextColor(if(ok)green else orange)})}
            rows.addView(label("${m.externalDlc.size} external DLCs: auto-export to output/dlcpacks/",13f));if(workspace.output.listFiles()?.isNotEmpty()==true)rows.addView(label("Output is not empty. Move previous results before patching.",13f).apply{setTextColor(orange)})
        }catch(e:Exception){status.text="Error: ${e.message}";selected=null;mapping=null};controls()
    }
    private fun startPatch(){val file=selected?:return;val m=mapping?:return;val reg=register.isChecked;val allow=raw.isChecked
        AlertDialog.Builder(this).setTitle("Patch archive copies?").setMessage("Original RPFs in input/ will not be modified. The OIV will be extracted to mod/. External DLCs will be repacked (x64 → android) into output/dlcpacks/. PC resources may not be compatible with Fuzzy; no format conversion is performed.").setNegativeButton("Cancel",null).setPositiveButton("Patch"){_,_->
            busy=true;controls();logView.text="";window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            worker.execute{try{val fresh=workspace.mapping(file);check(fresh.archives.keys==m.archives.keys){"OIV changed; refresh required"};workspace.extract(file,fresh,::log);val output=Patcher.patch(fresh,workspace,reg,allow,::log);log("SUCCESS: ${output.path}")}catch(e:Exception){log("ERROR: ${e.message}")}finally{runOnUiThread{busy=false;window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);scan()}}}
        }.show()
    }
    private fun log(s:String){runOnUiThread{val old=logView.text.toString().takeLast(18000);logView.text="$old$s\n"}}
}
