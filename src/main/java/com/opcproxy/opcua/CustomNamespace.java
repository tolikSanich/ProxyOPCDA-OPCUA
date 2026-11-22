package com.opcproxy.opcua;

import com.opcproxy.opcua.history.UaHistoryProvider;
import org.eclipse.milo.opcua.sdk.server.AddressSpace;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadResult;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadValueId;

import java.util.List;

/**
 * Namespace шлюза (Этап 7): вынесен из AddressSpaceBuilder в отдельный класс,
 * чтобы ServerStatusOpcUaService получал доступ к node manager'у (ТЗ 4.2 §5.2).
 * SubscriptionModel — DataChange-подписки UA-клиентов на наши узлы.
 */
public class CustomNamespace extends ManagedNamespaceWithLifecycle {

    private final SubscriptionModel subscriptionModel;
    private UaHistoryProvider historyProvider;

    public CustomNamespace(OpcUaServer server, String namespaceUri) {
        super(server, namespaceUri);
        this.subscriptionModel = new SubscriptionModel(server, this);
        getLifecycleManager().addLifecycle(subscriptionModel);
    }

    @Override
    public void onDataItemsCreated(List<DataItem> items) {
        subscriptionModel.onDataItemsCreated(items);
    }

    @Override
    public void onDataItemsModified(List<DataItem> items) {
        subscriptionModel.onDataItemsModified(items);
    }

    @Override
    public void onDataItemsDeleted(List<DataItem> items) {
        subscriptionModel.onDataItemsDeleted(items);
    }

    @Override
    public void onMonitoringModeChanged(List<MonitoredItem> items) {
        subscriptionModel.onMonitoringModeChanged(items);
    }
    public void setHistoryProvider(UaHistoryProvider p) { this.historyProvider = p; }
    @Override
    public List<HistoryReadResult> historyRead(
            AddressSpace.HistoryReadContext context,
            HistoryReadDetails readDetails,
            TimestampsToReturn timestamps,
            List<HistoryReadValueId> readValueIds) {

        if (historyProvider != null) {
            return historyProvider.historyRead(context, readDetails, timestamps, readValueIds);
        }
        List<HistoryReadResult> r =
                new java.util.ArrayList<>();
        for (var id : readValueIds) {
            r.add(new HistoryReadResult(
                    new StatusCode(
                            StatusCodes.Bad_HistoryOperationUnsupported),
                    null, null));
        }
        return r;
    }

}