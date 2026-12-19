package com.netcam.pro

import android.app.Application
import com.netcam.pro.core.StreamManager

class NetCamApp : Application() {
    val manager: StreamManager by lazy { StreamManager(this) }
}
