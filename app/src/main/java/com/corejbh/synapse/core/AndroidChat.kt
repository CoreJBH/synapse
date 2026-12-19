package com.corejbh.synapse.core

/**
 * v0.6.8 — [SynapseCore] adapted to the pure [ChatEngineProbe] the Chat turn
 * flow and its JVM tests drive. Only the serial → slot index mapping lives here
 * (the engine's SNN memory serial is `slot + 1`).
 */
fun SynapseCore.chatProbe(): ChatEngineProbe = object : ChatEngineProbe {
    override fun learningEnabled(): Boolean = this@chatProbe.learningEnabled()
    override fun recall(text: String): Int = this@chatProbe.recall(text)
    override fun lastSerial(): Int = this@chatProbe.lastSerial()
    override fun lastRecallScorePpm(): Int = this@chatProbe.lastRecallScorePpm()
    override fun hdcLastTier(): Int = this@chatProbe.hdcLastTier()
    override fun hdcLastMaxPpm(): Int = this@chatProbe.hdcLastMaxPpm()
    override fun hdcMatchLabel(): String = this@chatProbe.hdcMatchLabel()
    override fun hdcWmUsed(): Int = this@chatProbe.hdcWmUsed()
    override fun hdcLtmUsed(): Int = this@chatProbe.hdcLtmUsed()
    override fun memoryCount(): Int = this@chatProbe.memoryCount()
    override fun memoryLabelForSerial(serial: Int): String =
        if (serial > 0) memoryLabel(serial - 1) else ""

    override fun teach(text: String): Int = this@chatProbe.teach(text)
    override fun save() = this@chatProbe.save()
    override fun setStimulus(text: String) = this@chatProbe.setStimulus(text)
    override fun step(steps: Int) = this@chatProbe.step(steps)
    override fun pdLtp(): Long = this@chatProbe.pdLtp()
    override fun pdLtd(): Long = this@chatProbe.pdLtd()
    override fun timestep(): Long = this@chatProbe.timestep()
}
