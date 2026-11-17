package com.opcproxy.core;

/**
 * Аналог org.openscada.da.core.IODirection.
 *
 * Направление данных тега. В нашем шлюзе:
 *  - INPUT  — DA-теги (читаются с сервера) и CALC-теги (вычисляются);
 *  - OUTPUT — виртуальные команды и write-capable теги.
 *
 * Пока Tag в БД не различает read/write (это появится с P-E, когда добавим
 * Tag.attributes, включающие accessRights от OPC DA-сервера). До этого
 * TagValueSnapshot будет фиксировать INPUT для DA/CALC.
 */
public enum IODirection {
    INPUT,
    OUTPUT
}