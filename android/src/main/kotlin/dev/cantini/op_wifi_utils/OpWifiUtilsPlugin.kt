package dev.cantini.op_wifi_utils

import android.content.Context
import android.net.wifi.WifiNetworkSpecifier
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.core.app.ActivityCompat
import android.os.Build
import android.util.Log
import android.os.Handler
import android.os.Looper
import androidx.annotation.NonNull
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import java.util.concurrent.atomic.AtomicBoolean
import android.net.Network

class OpWifiUtilsPlugin : FlutterPlugin, MethodCallHandler {
  private lateinit var context: Context
  private lateinit var channel: MethodChannel
  private var connectivityManager: ConnectivityManager? = null

  override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
    context = binding.applicationContext
    channel = MethodChannel(binding.binaryMessenger, "op_wifi_utils")
    channel.setMethodCallHandler(this)
    connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
  }

  override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
    channel.setMethodCallHandler(null)
  }

  override fun onMethodCall(call: MethodCall, result: Result) {
    when (call.method) {
      "connectToWifi" -> {
        val ssid = call.argument<String>("ssid") ?: return result.error("MISSING_SSID", "SSID is required", null)
        val password = call.argument<String>("password")
        val joinOnce = call.argument<Boolean>("joinOnce") ?: true

        if (!joinOnce) {
          Log.w("OpWifiUtils", "joinOnce=false ignored: Android connections via WifiNetworkSpecifier are always temporary")
        }

        connectToWifi(ssid, password, result)
      }
      "disconnectFromWifi" -> {
        val ssid = call.argument<String>("ssid") ?: return result.error("MISSING_SSID", "SSID is required", null)
        disconnectFromWifi(ssid, result)
      }
      "isAvailable" -> result.success(true)
      "getCurrentSsid" -> getCurrentSsid(result)
      else -> result.notImplemented()
    }
  }

  private var activeCallback: ConnectivityManager.NetworkCallback? = null

  /**
   * On Android 13+ (API 33) NEARBY_WIFI_DEVICES is sufficient for the
   * WifiNetworkSpecifier / WifiInfo APIs used here. Below that,
   * ACCESS_FINE_LOCATION is required.
   */
  private fun hasWifiPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    } else {
      ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
  }

  private fun connectToWifi(ssid: String, password: String?, result: Result) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
      result.error("UNSUPPORTED", "Only Android 10+ is supported", null)
      return
    }

    if (!hasWifiPermission()) {
      result.error("PERMISSION_REQUIRED", "NEARBY_WIFI_DEVICES (Android 13+) or location permission required to connect to Wi-Fi", null)
      return
    }

    try {
      val builder = WifiNetworkSpecifier.Builder().setSsid(ssid)
      if (!password.isNullOrEmpty()) {
        builder.setWpa2Passphrase(password)
      }
      val wifiSpecifier = builder.build()

      val networkRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .setNetworkSpecifier(wifiSpecifier)
        .build()

      // Defensive: remove old callback if any
      try {
        activeCallback?.let {
          connectivityManager?.unregisterNetworkCallback(it)
          Log.d("OpWifiUtils", "Cleaned up previous callback")
        }
      } catch (e: Exception) {
        Log.w("OpWifiUtils", "Exception while cleaning old callback: $e")
      }
      ///
      /// Latest version to try: start
      ///
      val resultHandled = AtomicBoolean(false)

      val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
          if (!resultHandled.compareAndSet(false, true)) return
          try {
            connectivityManager?.bindProcessToNetwork(network)
            Log.d("OpWifiUtils", "Bound process to network: $network")
          } catch (e: Exception) {
            Log.e("OpWifiUtils", "Error binding to network: $e")
          }
          Handler(Looper.getMainLooper()).post {
            result.success(true)
          }
        }

        override fun onUnavailable() {
          if (!resultHandled.compareAndSet(false, true)) return
          try {
            activeCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
            activeCallback = null
          } catch (e: Exception) {
            Log.w("OpWifiUtils", "unregister in onUnavailable: $e")
          }
          Handler(Looper.getMainLooper()).post {
            result.error("UNAVAILABLE", "Could not connect to the Wi-Fi network", null)
          }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
          Log.d("OpWifiUtils", "Capabilities changed: $capabilities")
        }

        override fun onLost(network: Network) {
          try { connectivityManager?.bindProcessToNetwork(null) } catch (_: Exception) {}
          Log.w("OpWifiUtils", "Lost network: $network")
        }

        override fun onLosing(network: Network, maxMsToLive: Int) {
          Log.w("OpWifiUtils", "Losing network in $maxMsToLive ms")
        }
      }

      connectivityManager?.requestNetwork(networkRequest, callback /*, requestTimeoutMs */) // Use indefinite timeout
      activeCallback = callback
    } catch (e: Exception) {
      Log.e("OpWifiUtils", "Unexpected exception in connectToWifi: $e")
      Handler(Looper.getMainLooper()).post {
        result.error("EXCEPTION", "Unexpected error during connection: ${e.localizedMessage}", null)
      }
    }
  }
  private fun disconnectFromWifi(ssid: String, result: Result) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      try {
        connectivityManager?.bindProcessToNetwork(null)
      } catch (e: Exception) {
        Log.w("OpWifiUtils", "Failed to unbind process: $e")
      }
          
      activeCallback?.let {
        try {
          connectivityManager?.unregisterNetworkCallback(it)
          activeCallback = null
          Log.d("OpWifiUtils", "Unregistered network callback");
        } catch (e: Exception) {
          Log.w("OpWifiUtils", "Error while unregistering network callback: $e")
        }
      }
      Log.d("OpWifiUtils", "Disconnected from wifi");
      result.success(true)
    } else {
      result.error("UNSUPPORTED", "Disconnect only supported on Android 6.0+", null)
    }
  }

  private fun getCurrentSsid(result: Result) {
    if (!hasWifiPermission()) {
      Handler(Looper.getMainLooper()).post {
        result.error("PERMISSION_REQUIRED", "NEARBY_WIFI_DEVICES (Android 13+) or location permission required", null)
      }
      return
    }

    // Below Android 13, reading the SSID additionally requires device
    // location services to be enabled. With NEARBY_WIFI_DEVICES
    // (neverForLocation) on 13+ this is no longer necessary.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
      val isLocationEnabled = locationManager.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                              locationManager.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)

      if (!isLocationEnabled) {
        Handler(Looper.getMainLooper()).post {
          result.error("LOCATION_DISABLED", "Location services are disabled", null)
        }
        return
      }
    }

    val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    val ssid = wifiManager.connectionInfo.ssid?.removePrefix("\"")?.removeSuffix("\"") // Remove quotes
    if (ssid == null || ssid == "<unknown ssid>") {
      Handler(Looper.getMainLooper()).post {
        result.error("UNKNOWN_CURRENT_SSID", "Could not determine current SSID", null)
      }
      return
    }
    Handler(Looper.getMainLooper()).post {
      result.success(ssid)
    }
  }
}