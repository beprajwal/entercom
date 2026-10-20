package com.beprajwal.entercom.app.storage

import android.content.Context
import com.beprajwal.entercom.loop.FileLoopStore
import com.beprajwal.entercom.loop.LoopStore
import com.beprajwal.entercom.loop.NioLoopFiles

/** Blocking persistence; the service coordinator calls it on its serialized IO lane. */
class AndroidLoopStore(context: Context) : LoopStore by FileLoopStore(
    NioLoopFiles(context.filesDir.toPath().resolve("loops.json")),
    KeystoreLoopKeys(context.applicationContext),
)
