package com.copi.android

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** Placeholder screen. Sync service, settings, tile and share target arrive in later PRs. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<TextView>(R.id.label).text =
            getString(R.string.placeholder_label)
    }
}
