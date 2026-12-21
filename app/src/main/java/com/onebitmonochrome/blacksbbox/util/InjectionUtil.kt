package com.onebitmonochrome.blacksbbox.util

import com.onebitmonochrome.blacksbbox.data.AppsRepository
import com.onebitmonochrome.blacksbbox.view.apps.AppsFactory
import com.onebitmonochrome.blacksbbox.view.list.ListFactory

// Nhan Ban Ao 1.9: GMS-manager and fake-location factories removed with
// their screens (nothing could open them any more).
object InjectionUtil {

    private val appsRepository = AppsRepository()

    fun getAppsFactory(): AppsFactory {
        return AppsFactory(appsRepository)
    }

    fun getListFactory(): ListFactory {
        return ListFactory(appsRepository)
    }
}
