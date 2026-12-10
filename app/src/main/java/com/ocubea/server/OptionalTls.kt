package com.ocubea.server

import android.content.Context
import java.io.FileInputStream
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory

object OptionalTls {
    fun enabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences("ocubea", Context.MODE_PRIVATE)
        return prefs.getBoolean("tls_enabled", false)
    }

    fun serverSocketFactory(context: Context): SSLServerSocketFactory? {
        if (!enabled(context)) return null
        val prefs = context.getSharedPreferences("ocubea", Context.MODE_PRIVATE)
        val keyStorePath = prefs.getString("tls_keystore_path", null).orEmpty()
        if (keyStorePath.isBlank()) return null
        val keyStoreType = prefs.getString("tls_keystore_type", "BKS").orEmpty().ifEmpty { "BKS" }
        val password = prefs.getString("tls_keystore_password", "").orEmpty().toCharArray()
        val keyStore = KeyStore.getInstance(keyStoreType)
        FileInputStream(keyStorePath).use { keyStore.load(it, password) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, null)
        return sslContext.serverSocketFactory
    }
}
