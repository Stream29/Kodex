package io.github.stream29.kodex.app.cloudbackend

import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.routing.RoutingCall
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPipeline
import io.netty.handler.codec.http2.Http2ConnectionAdapter
import io.netty.handler.codec.http2.Http2FrameCodec
import io.netty.handler.codec.http2.Http2FrameListenerDecorator
import io.netty.handler.codec.http2.Http2Headers
import io.netty.handler.codec.http2.Http2Stream
import io.netty.handler.codec.http2.Http2StreamChannel
import io.netty.util.AttributeKey
import java.util.concurrent.ConcurrentHashMap

private val BusinessHttp2HeadKey =
    AttributeKey.valueOf<ConcurrentHashMap<Int, BusinessHttp2Head>>("KodexBusinessHttp2Head")

internal data class BusinessHttp2Head(val authority: String?, val endsRequest: Boolean)

/**
 * Ktor Netty 3.5 ignores END_STREAM on a HEADERS frame when exposing its body ByteChannel.
 * Preserve the exact initial framing signal rather than treating no Content-Length as no body.
 * Keep one marker per stream until Netty removes that stream. The app call dispatch and decoder
 * run on different event loops; do not read the decoder's mutable stream map from a call.
 */
internal fun ChannelPipeline.captureBusinessHttp2Head() {
    val codec = get(Http2FrameCodec::class.java) ?: return
    val heads = ConcurrentHashMap<Int, BusinessHttp2Head>()
    channel().attr(BusinessHttp2HeadKey).set(heads)
    codec.connection().addListener(object : Http2ConnectionAdapter() {
        override fun onStreamRemoved(stream: Http2Stream) {
            heads.remove(stream.id())
        }
    })
    val decoder = codec.decoder()
    decoder.frameListener(object : Http2FrameListenerDecorator(decoder.frameListener()) {
        private fun remember(streamId: Int, headers: Http2Headers, endStream: Boolean) {
            val path = headers.path()?.toString()?.substringBefore('?')
            if (headers.method() != null && path?.isCloudApiPath() == true) {
                heads[streamId] = BusinessHttp2Head(headers.authority()?.toString(), endStream)
            }
        }

        override fun onHeadersRead(ctx: ChannelHandlerContext, streamId: Int, headers: Http2Headers, padding: Int, endStream: Boolean) {
            remember(streamId, headers, endStream)
            super.onHeadersRead(ctx, streamId, headers, padding, endStream)
        }

        override fun onHeadersRead(
            ctx: ChannelHandlerContext, streamId: Int, headers: Http2Headers, streamDependency: Int,
            weight: Short, exclusive: Boolean, padding: Int, endStream: Boolean,
        ) {
            remember(streamId, headers, endStream)
            super.onHeadersRead(ctx, streamId, headers, streamDependency, weight, exclusive, padding, endStream)
        }
    })
}

internal fun RoutingCall.businessHttp2Head(): BusinessHttp2Head? {
    val stream = (pipelineCall.engineCall as? NettyApplicationCall)?.context?.channel() as? Http2StreamChannel ?: return null
    return stream.parent().attr(BusinessHttp2HeadKey).get()?.get(stream.stream().id())
}

internal fun RoutingCall.abortBusinessTransport() {
    // HTTP/2 owns a child channel per stream; never close its parent connection.
    (pipelineCall.engineCall as? NettyApplicationCall)?.context?.close()
}
