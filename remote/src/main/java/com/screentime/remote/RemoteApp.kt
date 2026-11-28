package com.screentime.remote

import android.app.Application
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions

class RemoteApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (FirebaseApp.getApps(this).isEmpty()) {
            val options = FirebaseOptions.Builder()
                .setProjectId("screentime24-7")
                .setApplicationId("1:800298528198:android:09ff2e2e1096a334a916c7")
                .setApiKey("AIzaSyARWiYmGNxBDzliYL8nXy0QqaBAw85OwD8")
                .setStorageBucket("screentime24-7.firebasestorage.app")
                .build()
            FirebaseApp.initializeApp(this, options)
        }
    }
}
