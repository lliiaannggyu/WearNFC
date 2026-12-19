package com.gohj99.wearnfc.sync

/** 局域网传输常量：手机与手表在同一 Wi-Fi 下直连，不依赖 Wear OS Data Layer。 */
object LanProtocol {
    const val PORT = 8765
    const val DISCOVERY_PORT = 8766
    const val DISCOVERY_PROBE = "WEARNFC_DISCOVER_V1"
    const val REQUEST_PATH = WearProtocol.REQUEST_PATH
}
