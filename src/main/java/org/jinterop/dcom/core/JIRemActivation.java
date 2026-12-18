//
// Overlay для org.openscada.jinterop.core (механизм перекрытия как у JIComServer).
// Источник: декомпиляция org.jinterop.dcom.core.JIRemActivation (j-Interop 2.1.8).
// Изменения против оригинала:
//   1) write(): детерминированный ненулевой [unique]-указатель pIIDs
//      (был new Object().hashCode() — новое значение на каждую попытку,
//      при 0 получился бы NULL-указатель при nIIDs=2);
//   2) write(): адрес клиента без знакового расширения (0xC0 писался как 0xFFC0);
//   3) write(): диагностический дамп НЕЗАШИФРОВАННОГО запроса активации
//      (-Dapp.opcda.dump-remact=true) — для разбора 0x80010111.
//

package org.jinterop.dcom.core;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import ndr.NdrException;
import ndr.NdrObject;
import ndr.NetworkDataRepresentation;
import org.jinterop.dcom.common.JIComVersion;
import org.jinterop.dcom.common.JIRuntimeException;
import org.jinterop.dcom.common.UUIDGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import rpc.core.UUID;

final class JIRemActivation extends NdrObject {
    private static final Logger logger = LoggerFactory.getLogger(JIRemActivation.class);

    /** Диагностический дамп незашифрованного запроса (читается при загрузке класса). */
    private static final boolean DUMP_REMACT = Boolean.getBoolean("app.opcda.dump-remact");
    /** A/B-переключатели: читать при запуске. */
    private static final boolean LEGACY_TAIL = Boolean.getBoolean("app.opcda.remact-legacy-tail");
    /** COMVERSION в ORPCTHIS: native Win10/11 шлёт 5.7; «5.2» — исторический j-Interop. */
    private static final boolean COM_52 = "5.2".equalsIgnoreCase(System.getProperty("app.opcda.comversion"));
    public static final int RPC_C_IMP_LEVEL_IDENTIFY = 2;
    public static final int RPC_C_IMP_LEVEL_IMPERSONATE = 3;
    private int impersonationLevel = 3;
    private int mode = 0;
    private String monikerName = null;
    private UUID clsid = null;
    private boolean activationSuccessful = false;
    private JIOrpcThat orpcthat = null;
    private byte[] oxid = null;
    private JIDualStringArray dualStringArrayForOxid = null;
    private String ipid = null;
    private int authenticationHint = -1;
    private JIComVersion comVersion = null;
    private int hresult = -1;
    private JIInterfacePointer mInterfacePointer = null;
    boolean isDual = false;
    String dispIpid = null;
    int dispRefs = 5;
    byte[] dispOid = null;

    public JIRemActivation(String clsid) {
        this.clsid = new UUID(clsid);
    }

    public void setMode(int mode) {
        this.mode = mode;
    }

    public void setClientImpersonationLevel(int implLevel) {
        this.impersonationLevel = implLevel;
    }

    public void setfileMonikerAtServer(String name) {
        if (name != null && !name.equalsIgnoreCase("")) {
            this.monikerName = name;
        }
    }

    public int getOpnum() {
        return 0;
    }

    public void write(NetworkDataRepresentation ndr) {
        encodeOrpcThis(ndr);
        UUID uuid = new UUID();
        uuid.parse(this.clsid.toString());

        try {
            uuid.encode(ndr, ndr.buf);
        } catch (NdrException e) {
            logger.warn("write", e);
        }

        if (this.monikerName == null) {
            ndr.writeUnsignedLong(0);
        } else {
            ndr.writeCharacterArray(this.monikerName.toCharArray(), 0, this.monikerName.length());
        }

        ndr.writeUnsignedLong(0);
        ndr.writeUnsignedLong(this.impersonationLevel);
        ndr.writeUnsignedLong(this.mode);
        ndr.writeUnsignedLong(2);
        // FIX 1: детерминированный ненулевой указатель pIIDs. Раньше — hashCode()
        // случайного объекта: другое значение на каждую попытку (мешает диффу
        // кадров), при 0 — NULL-указатель при nIIDs=2.
        ndr.writeUnsignedLong(0x00000001);
        ndr.writeUnsignedLong(2);
        uuid.parse("00000000-0000-0000-c000-000000000046");

        try {
            uuid.encode(ndr, ndr.buf);
        } catch (NdrException e) {
            logger.warn("write", e);
        }
        uuid.parse("00020400-0000-0000-c000-000000000046");

        try {
            uuid.encode(ndr, ndr.buf);
        } catch (NdrException e) {
            logger.warn("write", e);
        }

        ndr.writeUnsignedLong(1);   // cRequestedProtseqs
        ndr.writeUnsignedLong(1);   // conformance pointee (повтор max_count)
        ndr.writeUnsignedShort(7);  // aRequestedProtseqs[0] = ncacn_ip_tcp
        // КОНЕЦ STUB: полей после aRequestedProtseqs в [MS-DCOM] IRemoteActivation нет.
        // Исторический 10-байтный хвост (4×short «адрес клиента» + 0, из чужой подсети
        // 192.168.1.x) удалён: Wireshark помечал его как «Long frame (10 bytes)»,
        // native его не шлёт. Откат для A/B: -Dapp.opcda.remact-legacy-tail=true
        if (LEGACY_TAIL) {
            byte[] address = JISession.getLocalhostAddressAsIPbytes();
            ndr.writeUnsignedShort(address[0] & 0xFF);
            ndr.writeUnsignedShort(address[1] & 0xFF);
            ndr.writeUnsignedShort(address[2] & 0xFF);
            ndr.writeUnsignedShort(address[3] & 0xFF);
            ndr.writeUnsignedShort(0);
        }

        // FIX 3: дамп незашифрованного PDU ДО подписи/шифрования (processOutgoing).
        // Единственное место, где чистые байты RemoteActivation видны при level 6.
        if (DUMP_REMACT && logger.isDebugEnabled()) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            jcifs.util.Hexdump.hexdump(new PrintStream(baos),
                    ndr.getBuffer().getBuffer(), 0, ndr.getBuffer().getLength());
            logger.debug("[REMACT REQUEST UNSEALED] CLSID={}\n{}", this.clsid, baos);
        }
    }

    public void read(NetworkDataRepresentation ndr) {
        this.orpcthat = JIOrpcThat.decode(ndr);
        this.oxid = JIMarshalUnMarshalHelper.readOctetArrayLE(ndr, 8);
        int skipdual = ndr.readUnsignedLong();
        if (skipdual != 0) {
            ndr.readUnsignedLong();
            this.dualStringArrayForOxid = JIDualStringArray.decode(ndr);
        }

        try {
            UUID ipid2 = new UUID();
            ipid2.decode(ndr, ndr.getBuffer());
            this.ipid = ipid2.toString();
        } catch (NdrException e) {
            logger.warn("read", e);
        }

        this.authenticationHint = ndr.readUnsignedLong();
        this.comVersion = new JIComVersion();
        this.comVersion.setMajorVersion(ndr.readUnsignedShort());
        this.comVersion.setMinorVersion(ndr.readUnsignedShort());
        this.hresult = ndr.readUnsignedLong();
        if (this.hresult != 0) {
            throw new JIRuntimeException(this.hresult);
        } else {
            JIArray array = new JIArray(JIInterfacePointer.class, (int[]) null, 1, true);
            ArrayList listOfDefferedPointers = new ArrayList();
            array = (JIArray) JIMarshalUnMarshalHelper.deSerialize(ndr, array, listOfDefferedPointers, 0, new HashMap());
            int x = 0;

            while (x < listOfDefferedPointers.size()) {
                ArrayList newList = new ArrayList();
                JIPointer replacement = (JIPointer) JIMarshalUnMarshalHelper.deSerialize(ndr, listOfDefferedPointers.get(x), newList, 0, (Map) null);
                ((JIPointer) listOfDefferedPointers.get(x)).replaceSelfWithNewPointer(replacement);
                ++x;
                listOfDefferedPointers.addAll(x, newList);
            }

            JIInterfacePointer[] arrayObjs = (JIInterfacePointer[]) array.getArrayInstance();
            this.mInterfacePointer = arrayObjs[0];
            if (arrayObjs[1] != null) {
                this.isDual = true;
                JIInterfacePointer ptr = arrayObjs[1];
                this.dispIpid = ptr.getIPID();
                this.dispOid = ptr.getOID();
                this.dispRefs = ((JIStdObjRef) ptr.getObjectReference(1)).getPublicRefs();
            }

            array = new JIArray(Integer.class, (int[]) null, 1, true);
            JIMarshalUnMarshalHelper.deSerialize(ndr, array, (List) null, 0, (Map) null);
            this.activationSuccessful = true;
        }
    }
    /**
     * ORPCTHIS inline, вместо JIOrpcThis.encode: единственное отличие — COMVERSION
     * (native Win10/11 шлёт 5.7). Остальное байт-в-байт как JIOrpcThis.encode:
     * flags=0, reserved=0, свежий cid, extensions=NULL.
     */
    private static void encodeOrpcThis(NetworkDataRepresentation ndr) {
        if (COM_52) { ndr.writeUnsignedShort(5); ndr.writeUnsignedShort(2); }
        else        { ndr.writeUnsignedShort(5); ndr.writeUnsignedShort(7); }
        ndr.writeUnsignedLong(0);   // flags
        ndr.writeUnsignedLong(0);   // reserved
        UUID cid = new UUID(UUIDGenerator.generateID());
        try {
            cid.encode(ndr, ndr.buf);
        } catch (NdrException e) {
            throw new RuntimeException("ORPCTHIS cid encode", e);
        }
        ndr.writeUnsignedLong(0);   // extensions = NULL
    }
    public boolean isActivationSuccessful() {
        return this.activationSuccessful;
    }

    public JIOrpcThat getORPCThat() {
        return this.orpcthat;
    }

    public byte[] getOxid() {
        return this.oxid;
    }

    public JIDualStringArray getDualStringArrayForOxid() {
        return this.dualStringArrayForOxid;
    }

    public int getAuthenticationHint() {
        return this.authenticationHint;
    }

    public JIComVersion getComVersion() {
        return this.comVersion;
    }

    public int getHresult() {
        return this.hresult;
    }

    public JIInterfacePointer getMInterfacePointer() {
        return this.mInterfacePointer;
    }

    public String getIPID() {
        return this.ipid;
    }
}