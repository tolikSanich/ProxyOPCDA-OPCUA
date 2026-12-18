package rpc.security.ntlm;

import java.io.IOException;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;

import jcifs.ntlmssp.NtlmMessage;
import jcifs.ntlmssp.Type1Message;
import jcifs.ntlmssp.Type2Message;
import jcifs.ntlmssp.Type3Message;
import ndr.NdrBuffer;
import rpc.DefaultConnection;
import rpc.core.AuthenticationVerifier;

/**
 * ФИКС 0x80010111 (RPC_E_INVALID_HEADER) при активации на Windows с KB5004442
 * (DCOM hardening, фаза 2+): RemoteActivation требует уровень >= PKT_INTEGRITY(5).
 * Прежняя логика объявляла уровень защиты в sec_trailer по NTLMSSP-флагам
 * СООБЩЕНИЯ (getFlag(SEAL)?6:getFlag(SIGN)?5:2) — на части целей флаги Type1/Type3
 * не отражают rpc.ntlm.sign/seal: уровень заявлялся CONNECT(2) при фактически
 * подписываемых PDU (несовпадение — сервер отвергает по MS-RPCE) либо запросы
 * уходили вовсе без sec_trailer (auth_len=0). Теперь уровень заявляется строго
 * по КОНФИГУРАЦИИ и совпадает с тем, что DefaultConnection применит к PDU;
 * ключи сессии запрашиваются при любом включённом sign/seal, не только ntlm2.
 */
public class NtlmConnection extends DefaultConnection {

    private static final Logger logger = Logger.getLogger("org.jinterop");

    /** RPC_C_AUTHN_LEVEL_* (rpcdce.h). */
    private static final int RPC_C_AUTHN_LEVEL_CONNECT = 2;
    private static final int RPC_C_AUTHN_LEVEL_PKT_INTEGRITY = 5;
    private static final int RPC_C_AUTHN_LEVEL_PKT_PRIVACY = 6;

    private static int contextSerial;
    private NtlmAuthentication authentication;
    protected Properties properties;
    private NtlmMessage ntlm;

    public NtlmConnection(Properties properties) {
        this.authentication = new NtlmAuthentication(properties);
        this.properties = properties;
    }

    public void setTransmitLength(int transmitLength) {
        this.transmitBuffer = new NdrBuffer(new byte[transmitLength], 0);
    }

    public void setReceiveLength(int receiveLength) {
        this.receiveBuffer = new NdrBuffer(new byte[receiveLength], 0);
    }

    protected void incomingRebind(AuthenticationVerifier verifier) throws IOException {
        switch (verifier.body[8]) {
            case 1:
                this.contextId = verifier.contextId;
                this.ntlm = new Type1Message(verifier.body);
                break;
            case 2:
                this.ntlm = new Type2Message(verifier.body);
                break;
            case 3:
                Type2Message type2 = (Type2Message) this.ntlm;
                this.ntlm = new Type3Message(verifier.body);
                boolean usentlmv2 = Boolean.valueOf(this.properties.getProperty("rpc.ntlm.ntlm2"));
                if (usentlmv2) {
                    this.authentication.createSecurityWhenServer(this.ntlm);
                    this.setSecurity(this.authentication.getSecurity());
                }
                break;
            default:
                throw new IOException("Invalid NTLM message type.");
        }
    }

    protected AuthenticationVerifier outgoingRebind() throws IOException {
        final boolean wantSign = Boolean.valueOf(this.properties.getProperty("rpc.ntlm.sign"));
        final boolean wantSeal = Boolean.valueOf(this.properties.getProperty("rpc.ntlm.seal"));

        if (this.ntlm == null) {
            synchronized (NtlmConnection.class) {
                this.contextId = ++contextSerial;
            }
            this.ntlm = this.authentication.createType1();
        } else if (this.ntlm instanceof Type1Message) {
            this.ntlm = this.authentication.createType2((Type1Message) this.ntlm);
        } else {
            if (!(this.ntlm instanceof Type2Message)) {
                if (this.ntlm instanceof Type3Message) {
                    return null;
                }
                throw new IOException("Unrecognized NTLM message.");
            }
            Type2Message type2 = (Type2Message) this.ntlm;
            this.ntlm = this.authentication.createType3(type2);
            // Ключи нужны при любом включённом sign/seal — иначе DefaultConnection
            // не сможет подписать PDU при заявленном уровне 5/6.
            if (Boolean.valueOf(this.properties.getProperty("rpc.ntlm.ntlm2"))
                    || wantSign || wantSeal) {
                this.setSecurity(this.authentication.getSecurity());
            }
        }

        int protectionLevel = wantSeal ? RPC_C_AUTHN_LEVEL_PKT_PRIVACY
                : (wantSign ? RPC_C_AUTHN_LEVEL_PKT_INTEGRITY : RPC_C_AUTHN_LEVEL_CONNECT);

        if ((wantSign && !this.ntlm.getFlag(16)) || (wantSeal && !this.ntlm.getFlag(32))) {
            logger.warning("NTLM: rpc.ntlm.sign=" + wantSign + "/seal=" + wantSeal
                    + ", но NTLMSSP-сообщение флагов не несёт (sign=" + this.ntlm.getFlag(16)
                    + ", seal=" + this.ntlm.getFlag(32) + "); sec_trailer заявляет уровень "
                    + protectionLevel + ". Если сервер отвергнет активацию (0x80010111) —"
                    + " пришлите hex кадров BIND_ACK и AUTH3 из Wireshark.");
        }
        if (logger.isLoggable(Level.FINE)) {
            logger.fine("NTLM sec_trailer: declared auth level=" + protectionLevel
                    + " (seal=" + wantSeal + ", sign=" + wantSign + "), contextId=" + this.contextId);
        }
        return new AuthenticationVerifier(10, protectionLevel, this.contextId, this.ntlm.toByteArray());
    }
}