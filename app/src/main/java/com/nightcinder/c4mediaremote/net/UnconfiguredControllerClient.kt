package com.nightcinder.c4mediaremote.net

import com.nightcinder.c4mediaremote.data.Room

/**
 * Client used while no controller address is configured. Every call fails with
 * [ControllerException] so the UI reports the missing setting instead of trying
 * to connect to an empty host.
 */
class UnconfiguredControllerClient : ControllerClient {

    private fun fail(): Result<Unit> =
        Result.failure(ControllerException("Controller address not set"))

    override suspend fun play() = fail()
    override suspend fun pause() = fail()
    override suspend fun toggle() = fail()
    override suspend fun next() = fail()
    override suspend fun prev() = fail()
    override suspend fun mute() = fail()
    override suspend fun unmute() = fail()
    override suspend fun volumeUp() = fail()
    override suspend fun volumeDown() = fail()
    override suspend fun volumeSet(level: Int) = fail()
    override suspend fun setActiveRoom(room: Room) = fail()

    override suspend fun status(): Result<ControllerStatus> =
        Result.failure(ControllerException("Controller address not set"))
}
