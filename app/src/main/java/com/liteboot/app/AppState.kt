package com.liteboot.app

/** 全局运行状态，供 UI 和服务跨组件共享。 */
object AppState {
    @Volatile
    var running: Boolean = false
}
