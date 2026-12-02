package com.dynokore.gst.consoleBff.bootstrap

import com.dynokore.gst.consoleBff.adapters.session.ConsoleCsrfFilter
import com.dynokore.gst.consoleBff.adapters.session.JooqSessionStore
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** The CSRF check of state-changing console requests (TPL-18): the filter, registered after the read filter. */
@Configuration(proxyBeanMethods = false)
class CsrfConfiguration {
    @Bean
    fun consoleCsrfFilter(store: JooqSessionStore) = ConsoleCsrfFilter(store::csrfHashOfCookie)

    @Bean
    fun consoleCsrfFilterRegistration(filter: ConsoleCsrfFilter) =
        FilterRegistrationBean(filter).apply {
            order = ConsoleCsrfFilter.ORDER
            addUrlPatterns("/*")
        }
}
