/*
 * Copyright (C) 2024 pedroSG94.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.pedro.library.generic

import android.content.Context
import android.media.MediaCodec
import android.os.Build
import androidx.annotation.RequiresApi
import com.pedro.common.AudioCodec
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.common.onMainThreadHandler
import com.pedro.library.base.StreamBase
import com.pedro.encoder.input.sources.audio.AudioSource
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.encoder.input.sources.video.VideoSource
import com.pedro.library.util.streamclient.GenericStreamClient
import com.pedro.library.util.streamclient.RtmpStreamClient
import com.pedro.library.util.streamclient.RtspStreamClient
import com.pedro.library.util.streamclient.SrtStreamClient
import com.pedro.library.util.streamclient.StreamClientListener
import com.pedro.library.util.streamclient.UdpStreamClient
import com.pedro.rtmp.rtmp.RtmpClient
import com.pedro.rtsp.rtsp.RtspClient
import com.pedro.srt.srt.SrtClient
import com.pedro.udp.UdpClient
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Created by pedro on 14/3/22.
 *
 * If you use VideoManager.Source.SCREEN/AudioManager.Source.INTERNAL. Call
 * changeVideoSourceScreen/changeAudioSourceInternal is necessary to start it.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
class GenericStream(
    context: Context,
    private val connectChecker: ConnectChecker,
    videoSource: VideoSource,
    audioSource: AudioSource
): StreamBase(context, videoSource, audioSource) {

  private data class ExtraDestination(
    val endpoint: String,
    val type: ClientType,
    val rtmpClient: RtmpClient? = null,
    val rtspClient: RtspClient? = null,
    val srtClient: SrtClient? = null,
    val udpClient: UdpClient? = null
  )

  private val streamClientListener = object: StreamClientListener {
    override fun onRequestKeyframe() {
      requestKeyframe()
    }
  }
  private val rtmpClient = RtmpClient(connectChecker)
  private val rtspClient = RtspClient(connectChecker)
  private val srtClient = SrtClient(connectChecker)
  private val udpClient = UdpClient(connectChecker)
  private val streamClient = GenericStreamClient(
    RtmpStreamClient(rtmpClient, streamClientListener),
    RtspStreamClient(rtspClient, streamClientListener),
    SrtStreamClient(srtClient, streamClientListener),
    UdpStreamClient(udpClient, streamClientListener)
  )
  private var connectedType = ClientType.NONE
  private val extraDestinations = CopyOnWriteArrayList<ExtraDestination>()

  @Volatile private var currentVideoCodec = VideoCodec.H264
  @Volatile private var currentAudioCodec = AudioCodec.AAC
  @Volatile private var lastAudioSampleRate: Int? = null
  @Volatile private var lastAudioIsStereo: Boolean = true
  @Volatile private var lastSps: ByteBuffer? = null
  @Volatile private var lastPps: ByteBuffer? = null
  @Volatile private var lastVps: ByteBuffer? = null

  constructor(context: Context, connectChecker: ConnectChecker):
      this(context, connectChecker, Camera2Source(context), MicrophoneSource())

  override fun getStreamClient(): GenericStreamClient = streamClient

  fun getActiveDestinationCount(): Int {
    return (if (connectedType != ClientType.NONE) 1 else 0) + extraDestinations.size
  }

  /**
   * Starts streaming simultaneously to one or more endpoints (RTMP, RTMPS, RTSP, SRT, UDP).
   * The first endpoint uses the primary client; additional endpoints mirror the encoded audio
   * and video stream in parallel.
   */
  fun startMultiStream(
    endpoints: List<String>,
    extraConnectCheckerFactory: ((String) -> ConnectChecker)? = null
  ) {
    val cleanEndpoints = endpoints.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (cleanEndpoints.isEmpty()) {
      onMainThreadHandler {
        connectChecker.onConnectionFailed("No stream endpoints configured")
      }
      return
    }
    disconnectExtraDestinations()
    startStream(cleanEndpoints.first())
    for (extraEndpoint in cleanEndpoints.drop(1)) {
      val checker = extraConnectCheckerFactory?.invoke(extraEndpoint) ?: createSilentChecker()
      connectExtraDestination(extraEndpoint, checker)
    }
  }

  private fun connectExtraDestination(endPoint: String, checker: ConnectChecker) {
    val resolution = super.getVideoResolution()
    val fps = super.getVideoFps()
    val videoBitrate = super.getVideoBitrate()
    val audioBitrate = super.getAudioBitrate()
    val sampleRate = lastAudioSampleRate
    val isStereo = lastAudioIsStereo
    val sps = lastSps
    val pps = lastPps
    val vps = lastVps

    when {
      endPoint.startsWith("rtmp", ignoreCase = true) -> {
        val client = RtmpClient(checker).apply {
          setVideoCodec(currentVideoCodec)
          setAudioCodec(currentAudioCodec)
          if (sampleRate != null) setAudioInfo(sampleRate, isStereo)
          if (sps != null) setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
          setVideoResolution(resolution.width, resolution.height)
          setFps(fps)
          setVideoBitrate(videoBitrate)
          setAudioBitrate(audioBitrate)
        }
        extraDestinations.add(ExtraDestination(endPoint, ClientType.RTMP, rtmpClient = client))
        client.connect(endPoint)
      }
      endPoint.startsWith("rtsp", ignoreCase = true) -> {
        val client = RtspClient(checker).apply {
          setVideoCodec(currentVideoCodec)
          setAudioCodec(currentAudioCodec)
          if (sampleRate != null) setAudioInfo(sampleRate, isStereo)
          if (sps != null) setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
        }
        extraDestinations.add(ExtraDestination(endPoint, ClientType.RTSP, rtspClient = client))
        client.connect(endPoint)
      }
      endPoint.startsWith("srt", ignoreCase = true) -> {
        val client = SrtClient(checker).apply {
          setVideoCodec(currentVideoCodec)
          setAudioCodec(currentAudioCodec)
          if (sampleRate != null) setAudioInfo(sampleRate, isStereo)
          if (sps != null) setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
        }
        extraDestinations.add(ExtraDestination(endPoint, ClientType.SRT, srtClient = client))
        client.connect(endPoint)
      }
      endPoint.startsWith("udp", ignoreCase = true) -> {
        val client = UdpClient(checker).apply {
          setVideoCodec(currentVideoCodec)
          setAudioCodec(currentAudioCodec)
          if (sampleRate != null) setAudioInfo(sampleRate, isStereo)
          if (sps != null) setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
        }
        extraDestinations.add(ExtraDestination(endPoint, ClientType.UDP, udpClient = client))
        client.connect(endPoint)
      }
      else -> {
        onMainThreadHandler {
          checker.onConnectionFailed("Unsupported protocol for $endPoint. Only support rtmp, rtsp, srt and udp")
        }
      }
    }
  }

  private fun disconnectExtraDestinations() {
    for (dest in extraDestinations) {
      runCatching {
        when (dest.type) {
          ClientType.RTMP -> dest.rtmpClient?.disconnect()
          ClientType.RTSP -> dest.rtspClient?.disconnect()
          ClientType.SRT -> dest.srtClient?.disconnect()
          ClientType.UDP -> dest.udpClient?.disconnect()
          else -> {}
        }
      }
    }
    extraDestinations.clear()
  }

  private fun cloneBuffer(buffer: ByteBuffer?): ByteBuffer? {
    if (buffer == null) return null
    val duplicate = buffer.duplicate()
    val copy = ByteBuffer.allocate(duplicate.remaining())
    copy.put(duplicate)
    copy.flip()
    return copy
  }

  private fun createSilentChecker(): ConnectChecker = object : ConnectChecker {
    override fun onConnectionStarted(url: String) = Unit
    override fun onConnectionSuccess() = Unit
    override fun onConnectionFailed(reason: String) = Unit
    override fun onDisconnect() = Unit
    override fun onAuthError() = Unit
    override fun onAuthSuccess() = Unit
  }

  override fun setVideoCodecImp(codec: VideoCodec) {
    if (codec != VideoCodec.H264 && codec != VideoCodec.H265) {
      throw IllegalArgumentException("Unsupported codec: ${codec.name}. Generic only support video ${VideoCodec.H264.name} and ${VideoCodec.H265.name}")
    }
    currentVideoCodec = codec
    rtmpClient.setVideoCodec(codec)
    rtspClient.setVideoCodec(codec)
    srtClient.setVideoCodec(codec)
    udpClient.setVideoCodec(codec)
    for (dest in extraDestinations) {
      dest.rtmpClient?.setVideoCodec(codec)
      dest.rtspClient?.setVideoCodec(codec)
      dest.srtClient?.setVideoCodec(codec)
      dest.udpClient?.setVideoCodec(codec)
    }
  }

  override fun setAudioCodecImp(codec: AudioCodec) {
    if (codec != AudioCodec.AAC) {
      throw IllegalArgumentException("Unsupported codec: ${codec.name}. Generic only support audio ${AudioCodec.AAC.name}")
    }
    currentAudioCodec = codec
    rtmpClient.setAudioCodec(codec)
    rtspClient.setAudioCodec(codec)
    srtClient.setAudioCodec(codec)
    udpClient.setAudioCodec(codec)
    for (dest in extraDestinations) {
      dest.rtmpClient?.setAudioCodec(codec)
      dest.rtspClient?.setAudioCodec(codec)
      dest.srtClient?.setAudioCodec(codec)
      dest.udpClient?.setAudioCodec(codec)
    }
  }

  override fun onAudioInfoImp(sampleRate: Int, isStereo: Boolean) {
    lastAudioSampleRate = sampleRate
    lastAudioIsStereo = isStereo
    rtmpClient.setAudioInfo(sampleRate, isStereo)
    rtspClient.setAudioInfo(sampleRate, isStereo)
    srtClient.setAudioInfo(sampleRate, isStereo)
    udpClient.setAudioInfo(sampleRate, isStereo)
    for (dest in extraDestinations) {
      dest.rtmpClient?.setAudioInfo(sampleRate, isStereo)
      dest.rtspClient?.setAudioInfo(sampleRate, isStereo)
      dest.srtClient?.setAudioInfo(sampleRate, isStereo)
      dest.udpClient?.setAudioInfo(sampleRate, isStereo)
    }
  }

  override fun startStreamImp(endPoint: String) {
    streamClient.connecting(endPoint)
    if (endPoint.startsWith("rtmp", ignoreCase = true)) {
      connectedType = ClientType.RTMP
      val resolution = super.getVideoResolution()
      rtmpClient.setVideoResolution(resolution.width, resolution.height)
      rtmpClient.setFps(super.getVideoFps())
      rtmpClient.setVideoBitrate(super.getVideoBitrate())
      rtmpClient.setAudioBitrate(super.getAudioBitrate())
      rtmpClient.connect(endPoint)
    } else if (endPoint.startsWith("rtsp", ignoreCase = true)) {
      connectedType = ClientType.RTSP
      rtspClient.connect(endPoint)
    } else if (endPoint.startsWith("srt", ignoreCase = true)) {
      connectedType = ClientType.SRT
      srtClient.connect(endPoint)
    } else if (endPoint.startsWith("udp", ignoreCase = true)) {
      connectedType = ClientType.UDP
      udpClient.connect(endPoint)
    } else {
      onMainThreadHandler {
        connectChecker.onConnectionFailed("Unsupported protocol. Only support rtmp, rtsp and srt")
      }
    }
  }

  override fun stopStreamImp() {
    disconnectExtraDestinations()
    when (connectedType) {
      ClientType.RTMP -> rtmpClient.disconnect()
      ClientType.RTSP -> rtspClient.disconnect()
      ClientType.SRT -> srtClient.disconnect()
      ClientType.UDP -> udpClient.disconnect()
      else -> {}
    }
    connectedType = ClientType.NONE
  }

  override fun getAudioDataImp(audioBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
    val hasExtras = extraDestinations.isNotEmpty()
    val primaryBuffer = if (hasExtras) audioBuffer.duplicate() else audioBuffer
    when (connectedType) {
      ClientType.RTMP -> rtmpClient.sendAudio(primaryBuffer, info)
      ClientType.RTSP -> rtspClient.sendAudio(primaryBuffer, info)
      ClientType.SRT -> srtClient.sendAudio(primaryBuffer, info)
      ClientType.UDP -> udpClient.sendAudio(primaryBuffer, info)
      else -> {}
    }
    if (hasExtras) {
      for (dest in extraDestinations) {
        when (dest.type) {
          ClientType.RTMP -> dest.rtmpClient?.sendAudio(audioBuffer.duplicate(), info)
          ClientType.RTSP -> dest.rtspClient?.sendAudio(audioBuffer.duplicate(), info)
          ClientType.SRT -> dest.srtClient?.sendAudio(audioBuffer.duplicate(), info)
          ClientType.UDP -> dest.udpClient?.sendAudio(audioBuffer.duplicate(), info)
          else -> {}
        }
      }
    }
  }

  override fun onVideoInfoImp(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
    lastSps = cloneBuffer(sps)
    lastPps = cloneBuffer(pps)
    lastVps = cloneBuffer(vps)
    val hasExtras = extraDestinations.isNotEmpty()
    val primarySps = if (hasExtras) sps.duplicate() else sps
    val primaryPps = if (hasExtras) pps?.duplicate() else pps
    val primaryVps = if (hasExtras) vps?.duplicate() else vps
    rtmpClient.setVideoInfo(primarySps, primaryPps, primaryVps)
    rtspClient.setVideoInfo(primarySps, primaryPps, primaryVps)
    srtClient.setVideoInfo(primarySps, primaryPps, primaryVps)
    udpClient.setVideoInfo(primarySps, primaryPps, primaryVps)
    if (hasExtras) {
      for (dest in extraDestinations) {
        dest.rtmpClient?.setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
        dest.rtspClient?.setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
        dest.srtClient?.setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
        dest.udpClient?.setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
      }
    }
  }

  override fun getVideoDataImp(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
    val hasExtras = extraDestinations.isNotEmpty()
    val primaryBuffer = if (hasExtras) videoBuffer.duplicate() else videoBuffer
    when (connectedType) {
      ClientType.RTMP -> rtmpClient.sendVideo(primaryBuffer, info)
      ClientType.RTSP -> rtspClient.sendVideo(primaryBuffer, info)
      ClientType.SRT -> srtClient.sendVideo(primaryBuffer, info)
      ClientType.UDP -> udpClient.sendVideo(primaryBuffer, info)
      else -> {}
    }
    if (hasExtras) {
      for (dest in extraDestinations) {
        when (dest.type) {
          ClientType.RTMP -> dest.rtmpClient?.sendVideo(videoBuffer.duplicate(), info)
          ClientType.RTSP -> dest.rtspClient?.sendVideo(videoBuffer.duplicate(), info)
          ClientType.SRT -> dest.srtClient?.sendVideo(videoBuffer.duplicate(), info)
          ClientType.UDP -> dest.udpClient?.sendVideo(videoBuffer.duplicate(), info)
          else -> {}
        }
      }
    }
  }
}
