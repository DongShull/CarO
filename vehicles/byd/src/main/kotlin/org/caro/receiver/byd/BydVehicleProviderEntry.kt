package org.caro.receiver.byd

import org.caro.receiver.vehicle.api.Vehicle
import org.caro.receiver.vehicle.api.VehicleFingerprint
import org.caro.receiver.vehicle.api.VehicleHost
import org.caro.receiver.vehicle.api.VehicleProvider

/** ServiceLoader 发现入口（独立无参类；原有 [BydVehicleProvider] 单例/常量保持不变）。 */
class BydVehicleProviderEntry : VehicleProvider {
    override val id: String get() = BydVehicleProvider.id
    override val displayName: String get() = BydVehicleProvider.displayName
    override val detectionEntryActions: Set<String> get() = BydVehicleProvider.detectionEntryActions
    override fun matches(fingerprint: VehicleFingerprint): Boolean = BydVehicleProvider.matches(fingerprint)
    override fun create(host: VehicleHost): Vehicle = BydVehicleProvider.create(host)
}
