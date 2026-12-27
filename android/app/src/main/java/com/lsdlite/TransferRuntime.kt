package com.lsdlite

import android.app.Application
import androidx.annotation.MainThread
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner

/**
 * 一个进程只有一套传输任务。界面和接收服务各自持有使用权，
 * 最后一个离开时再停止发现、蓝牙和待发送检查。
 */
internal object TransferRuntime : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    private val clients = mutableSetOf<Any>()

    @MainThread
    fun acquire(client: Any, app: Application): MainViewModel {
        val model = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(app))[MainViewModel::class.java]
        clients.add(client)
        return model
    }

    @MainThread
    fun release(client: Any) {
        if (clients.remove(client) && clients.isEmpty()) viewModelStore.clear()
    }
}

internal class TransferLease(app: Application) : AndroidViewModel(app) {
    val model = TransferRuntime.acquire(this, app)
    override fun onCleared() = TransferRuntime.release(this)
}
