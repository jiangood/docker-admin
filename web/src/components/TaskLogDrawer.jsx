import React from 'react'
import {Drawer} from 'antd'
import LogView from './LogView'
import {FillSpace} from '@jiangood/open-admin'

/**
 * 统一任务日志抽屉：支持 ws/http 传输。
 * - ws：连接 wsUrl（默认 /admin/ws/task-log/{logId}）实时 tail
 * - http：当前实现回退为 ws（docker-admin 以 WS 为主）；如需 HTTP 可传入自定义查看方式
 */
export default class extends React.Component {

    render() {
        const {open, logId, title, onClose, onEnd, width, transport = 'ws', wsUrl} = this.props
        const url = wsUrl || (logId ? '/admin/ws/task-log/' + logId : null)
        return <Drawer title={title || '任务日志'} size={width || 860} open={open}
                       mask={{closable: false}}
                       onClose={onClose}
                       styles={{body: {padding: 12}}}>
            {open && logId && url
                ? <FillSpace>
                    {({height}) => <LogView key={logId}
                                            url={url}
                                            websocket={true}
                                            height={height}
                                            onClose={onEnd}/>}
                </FillSpace>
                : null}
        </Drawer>
    }
}
