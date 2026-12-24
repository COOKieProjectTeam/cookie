package com.cookie.platform.web

import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.util.UUID

private val traceParent = Regex("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})")

/** Capture on the servlet thread, before the blocking client switches to its own virtual thread. */
fun outgoingTrace(): String? {
    val request = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request ?: return null
    val header = request.getHeaders("traceparent").toList().singleOrNull() ?: return null
    val (trace, parent, flags) = traceParent.matchEntire(header)?.destructured ?: return null
    if (trace.all { it=='0' } || parent.all { it=='0' }) return null
    val span = UUID.randomUUID().toString().replace("-", "").take(16)
    return "00-$trace-$span-$flags"
}
