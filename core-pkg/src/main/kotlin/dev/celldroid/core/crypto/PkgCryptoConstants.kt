package dev.celldroid.core.crypto

/**
 * Constantes criptográficas públicas e limites do formato de pacotes.
 * Parâmetros da curva VSH/HAN 160-bit atribuídos a PS3Xploit/PS3xploit-resigner (GPL-3.0).
 */
object PkgCryptoConstants {
    /** Tamanho seguro máximo por parte em sistemas FAT32 (4 GiB - 64 KiB = 4.294.901.760 bytes). */
    const val FAT32_SAFE_SPLIT_SIZE: Long = 0xFFFF0000L

    private val GPKG_KEY_PS3_RAW = hexToBytes("2E7B71D7C9C9A14EA3221F188828B8F8")
    private val GPKG_KEY_PSP_RAW = hexToBytes("07F2C68290B50D2C33818D709B60E62B")

    private val EC_P_RAW = hexToBytes("FFFFFFFFFFFFFFFF00000001FFFFFFFFFFFFFFFF")
    private val EC_A_RAW = hexToBytes("FFFFFFFFFFFFFFFF00000001FFFFFFFFFFFFFFFC")
    private val EC_B_RAW = hexToBytes("A68BEDC33418029C1D3CE33B9A321FCCBB9E0F0B")
    private val EC_N_RAW = hexToBytes("FFFFFFFFFFFFFFFEFFFFB5AE3C523E63944F2127")
    private val EC_GX_RAW = hexToBytes("128EC4256487FD8FDF64E2437BC0A1F6D5AFDE2C")
    private val EC_GY_RAW = hexToBytes("5958557EB1DB001260425524DBC379D5AC5F4ADF")

    private val HAN_EC_PRIV_RAW = hexToBytes("BF21224B041F29549DB25E9AADE19E720A1FE0F1")
    private val HAN_EC_PUB_X_RAW = hexToBytes("948DA13E8CAFD5BA0E90CE434461BB327FE7E080")
    private val HAN_EC_PUB_Y_RAW = hexToBytes("475EAA0AD3AD4F5B6247A7FDA86DF69790196773")

    val GPKG_KEY_PS3: ByteArray get() = GPKG_KEY_PS3_RAW.clone()
    val GPKG_KEY_PSP: ByteArray get() = GPKG_KEY_PSP_RAW.clone()

    val EC_P: ByteArray get() = EC_P_RAW.clone()
    val EC_A: ByteArray get() = EC_A_RAW.clone()
    val EC_B: ByteArray get() = EC_B_RAW.clone()
    val EC_N: ByteArray get() = EC_N_RAW.clone()
    val EC_GX: ByteArray get() = EC_GX_RAW.clone()
    val EC_GY: ByteArray get() = EC_GY_RAW.clone()

    val HAN_EC_PRIV: ByteArray get() = HAN_EC_PRIV_RAW.clone()
    val HAN_EC_PUB_X: ByteArray get() = HAN_EC_PUB_X_RAW.clone()
    val HAN_EC_PUB_Y: ByteArray get() = HAN_EC_PUB_Y_RAW.clone()

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Hex inválido: comprimento ímpar (${clean.length})" }
        return ByteArray(clean.length / 2) { i ->
            val idx = i * 2
            clean.substring(idx, idx + 2).toInt(16).toByte()
        }
    }
}
