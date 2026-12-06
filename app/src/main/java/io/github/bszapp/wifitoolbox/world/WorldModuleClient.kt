package io.github.bszapp.wifitoolbox.world

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.service.IMainService

/** 应用侧通用模块事务；这里只封送Parcelable，不解释模块消息。 */
internal fun IMainService.transactModule(
    world: String,
    module: Long,
    request: Parcelable,
    attachment: ParcelFileDescriptor? = null,
): ParcelFileDescriptor = PagedDataTransport.encode(request).use { encoded ->
    transactWorldModule(world, module, encoded, attachment)
}
