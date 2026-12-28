package com.trib3.server.config.dropwizard

import ch.qos.logback.access.common.PatternLayout
import ch.qos.logback.access.common.spi.IAccessEvent
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.filter.Filter
import ch.qos.logback.core.pattern.PatternLayoutBase
import ch.qos.logback.core.spi.FilterReply
import com.fasterxml.jackson.annotation.JacksonInject
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.OptBoolean
import com.trib3.server.config.TribeApplicationConfig
import io.dropwizard.logging.common.async.AsyncAppenderFactory
import io.dropwizard.logging.common.filter.LevelFilterFactory
import io.dropwizard.logging.common.filter.NullLevelFilterFactory
import io.dropwizard.logging.common.layout.LayoutFactory
import io.dropwizard.request.logging.LogbackAccessRequestLog
import io.dropwizard.request.logging.LogbackAccessRequestLogFactory
import io.dropwizard.request.logging.async.AsyncAccessEventAppenderFactory
import io.dropwizard.request.logging.layout.SafeRequestParameterConverter
import jakarta.servlet.http.HttpServletResponse
import org.eclipse.jetty.server.RequestLog
import org.slf4j.LoggerFactory
import java.util.TimeZone

private const val FAST_RESPONSE_TIME = 200

/**
 * [PatternLayout] like dropwizard's LogbackAccessRequestLayout, but that also includes the
 * request Id read from the response headers, and timestamp in the same layout we use for the
 * regular application log.
 */
class RequestIdLogbackAccessRequestLayout(
    context: LoggerContext,
    timeZone: TimeZone,
) : PatternLayout() {
    init {
        // Reimplement's dropwizard's LogbackAccessRequestLayout until upstream is compatible with logback 1.6.x+
        // see https://github.com/dropwizard/dropwizard/pull/11265
        outputPatternAsHeader = false
        pattern =
            "%t{ISO8601,UTC} [%responseHeader{X-Request-Id}] %h %l %u [%t{dd/MMM/yyyy:HH:mm:ss Z," + timeZone.getID() +
            "}] \"%r\" %s %b \"%i{Referer}\" \"%i{User-Agent}\" %D"
        this.context = context
    }

    companion object {
        init {
            PatternLayout.ACCESS_DEFAULT_CONVERTER_SUPPLIER_MAP.put("requestParameter") {
                SafeRequestParameterConverter()
            }
            PatternLayout.ACCESS_DEFAULT_CONVERTER_SUPPLIER_MAP.put("reqParameter") {
                SafeRequestParameterConverter()
            }
        }
    }
}

/**
 * Layout factory that returns a [RequestIdLogbackAccessRequestLayout]
 */
class RequestIdLogbackAccessRequestLayoutFactory : LayoutFactory<IAccessEvent> {
    override fun build(
        context: LoggerContext,
        timeZone: TimeZone,
    ): PatternLayoutBase<IAccessEvent> = RequestIdLogbackAccessRequestLayout(context, timeZone)
}

/**
 * Configure the requestLog to skip logging of fast, OK ping responses to avoid
 * cluttering the logs with, eg, ELB health check requests.  Also set the requestLog
 * layout pattern to include timestamp and requestId prefix.
 */
@JsonTypeName("filtered-logback-access")
class FilteredLogbackAccessRequestLogFactory(
    @param:JacksonInject(useInput = OptBoolean.FALSE) @JsonIgnore
    private val appConfig: TribeApplicationConfig,
) : LogbackAccessRequestLogFactory() {
    override fun build(name: String): RequestLog {
        // almost the same as super.build(), differences are commented
        val logger =
            LoggerFactory.getLogger("http.request") as Logger
        logger.isAdditive = false

        val context = logger.loggerContext

        val requestLog = LogbackAccessRequestLog()

        val levelFilterFactory: LevelFilterFactory<IAccessEvent> = NullLevelFilterFactory()
        val asyncAppenderFactory: AsyncAppenderFactory<IAccessEvent> = AsyncAccessEventAppenderFactory()
        // set layout factory to include timestamp and requestId prefix
        val layoutFactory: LayoutFactory<IAccessEvent> = RequestIdLogbackAccessRequestLayoutFactory()

        // add successful ping/prometheus scrape filter
        val ignorePaths = setOf("${appConfig.appContextPath}/ping", "${appConfig.adminContextPath}/prometheus")

        val pingFilter =
            object : Filter<IAccessEvent>() {
                override fun decide(event: IAccessEvent): FilterReply {
                    if (
                        ignorePaths.contains(event.requestURI) &&
                        event.statusCode == HttpServletResponse.SC_OK &&
                        event.elapsedTime < FAST_RESPONSE_TIME
                    ) {
                        return FilterReply.DENY
                    }
                    return FilterReply.NEUTRAL
                }
            }
        for (output in appenders) {
            val appender = output.build(context, name, layoutFactory, levelFilterFactory, asyncAppenderFactory)
            appender.addFilter(pingFilter)
            requestLog.addAppender(appender)
        }

        return requestLog
    }
}
