package com.ttxz.autoslide.ui

import android.os.Bundle
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import com.ttxz.autoslide.R

/** 使用教程：直接加载 assets/tutorial.html */
class TutorialActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.tutorial_title)
        val web = WebView(this)
        web.loadUrl("file:///android_asset/tutorial.html")
        setContentView(web)
    }
}
