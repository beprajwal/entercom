package com.beprajwal.entercom.tiles

import android.service.quicksettings.TileService
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTileService

/** Robolectric 4.15 ShadowTileService is not a ShadowService: inherited Service.onDestroy
 * casts it to ShadowService and throws. Only framework teardown is replaced; our owner cleanup runs. */
@Implements(TileService::class)
class TileLifecycleShadow:ShadowTileService() {
    @Implementation fun onDestroy()=Unit
}
