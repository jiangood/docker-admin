import React from 'react'
import {Alert, Button, Card, Checkbox, message, Modal, Result, Space, Spin, Tabs, Tag, Typography} from 'antd'
import {ReloadOutlined} from '@ant-design/icons'
import {HttpClient, Page, PageUtils, PermUtils} from '@jiangood/open-admin'
import ContainerInfo from '../../components/container/ContainerInfo'
import ContainerConfig from '../../components/container/ContainerConfig'
import ContainerLogs from '../../components/container/ContainerLogs'
import ContainerStats from '../../components/container/ContainerStats'
import ContainerFiles from '../../components/container/ContainerFiles'
import ContainerConsole from '../../components/container/ContainerConsole'
import ConvertToAppModal from '../../components/ConvertToAppModal'
import {formatRunningDuration, formatTime, isRunningState, stateColor, stateLabel, wsContainerLogPath} from '../../components/container/utils'

export const pageMeta = {
    title: '容器详情',
}

/** 页签内容区最小高度：窗口很矮时也不至于只剩一条缝 */
const MIN_PANE_HEIGHT = 360

/**
 * 还没拿到 DOM 时的兜底估算：视口里不属于页签内容的固定部分
 * （后台页签条、页面内边距、基本信息卡、页签卡的内边距与页签条）。
 * 正常渲染后会按实际布局测量（见 measurePaneHeight），这里只保证首屏不至于太离谱。
 */
const FALLBACK_CHROME = 350

/**
 * 容器详情页（独立页面，替代原来的容器弹窗）。
 * <p>
 * 入口：主机详情页的容器列表 / 监控表、应用详情页「容器日志」（应用详情页只保留日志，不再提供跳转入口）。
 * 参数：{@code hostId} + {@code containerId}（主机维度），或 {@code appId}（应用维度，额外校验数据权限）。
 * 页签默认停在日志。
 * <p>
 * 上方是基本信息与操作，下方是横向页签（日志 / 监控 / 文件 / 终端 / 详情）。
 * 页签开启 destroyOnHidden：切走即关闭日志 / 终端 / 监控的 WebSocket 与轮询，回来时重新拉取。
 */
export default class extends React.Component {

    state = {
        params: PageUtils.currentParams(),
        loading: true,
        detail: null,
        error: null,
        activeKey: 'logs',
        paneHeight: MIN_PANE_HEIGHT,

        // 删除确认弹窗：运行中的容器必须显式勾选「强制删除」（Docker 拒绝普通删除）
        removeOpen: false,
        removeForce: false,
        removing: false,
        // 删除失败时留在弹窗里展示原因，方便用户处理后重试
        removeError: null,

        // 容器操作按钮的 loading 状态：'start' / 'stop' / 'restart' / null
        actionLoading: null,

        // 「容器转为应用」弹窗
        convertOpen: false,
    }

    /** 页签卡片的 DOM 引用：按真实布局计算页签内容区高度 */
    cardRef = React.createRef()

    componentDidMount() {
        this.setState({paneHeight: this.measurePaneHeight()})
        window.addEventListener('resize', this.handleResize)
        this.load()
    }

    componentDidUpdate(prevProps, prevState) {
        // 容器信息变化会改变上方基本信息卡的高度（状态、长名字、页签条换行），需要重新量一次；
        // 其余渲染（弹窗开关、按钮 loading）不影响页签区域，不必反复测量。
        if (prevState.detail !== this.state.detail) {
            this.handleResize()
        }
    }

    componentWillUnmount() {
        window.removeEventListener('resize', this.handleResize)
    }

    /**
     * 页签内容区高度：从页签内容真正的起点量到滚动容器底部（{@code .oa-page}），
     * 让日志 / 终端 / 监控正好填满页面，既不留大片空白，也不会把页面撑出滚动条。
     * 拿不到 DOM（首屏、异常）时退回按视口估算。
     */
    measurePaneHeight = () => {
        const card = this.cardRef.current
        const page = card && card.closest('.oa-page')
        // antd 6（@rc-component/tabs）里页签内容容器叫 body-holder，旧版叫 content-holder
        const holder = card && card.querySelector('.ant-tabs-body-holder, .ant-tabs-content-holder')
        if (!card || !page || !holder || !(page.clientHeight > 0)) {
            return Math.max(MIN_PANE_HEIGHT, (window.innerHeight || 0) - FALLBACK_CHROME)
        }
        const pageRect = page.getBoundingClientRect()
        // 内容起点在滚动容器内容坐标里的位置：加上当前滚动量，滚动前后量出来的值一致
        const contentTop = holder.getBoundingClientRect().top - pageRect.top + (page.scrollTop || 0)
        const body = card.querySelector('.ant-card-body')
        const bodyPaddingBottom = body ? parseFloat(window.getComputedStyle(body).paddingBottom) || 0 : 0
        const cardBorderBottom = parseFloat(window.getComputedStyle(card).borderBottomWidth) || 0
        const pagePaddingBottom = parseFloat(window.getComputedStyle(page).paddingBottom) || 0
        const available = page.clientHeight - contentTop - bodyPaddingBottom - cardBorderBottom - pagePaddingBottom
        return Math.max(MIN_PANE_HEIGHT, Math.floor(available))
    }

    handleResize = () => {
        const paneHeight = this.measurePaneHeight()
        if (Math.abs(paneHeight - this.state.paneHeight) > 1) {
            this.setState({paneHeight})
        }
    }

    /** 读取容器 inspect：应用维度走 admin/app/containerDetail（带组织数据权限），主机维度走主机 + 容器 */
    load = () => {
        const {hostId, containerId, appId} = this.state.params
        const request = appId
            ? HttpClient.get('admin/app/containerDetail', {id: appId}, {toastError: false})
            : (hostId && containerId
                ? HttpClient.get('admin/container/inspect', {hostId, containerId}, {toastError: false})
                : null)
        if (!request) {
            this.setState({loading: false, error: '缺少容器信息'})
            return
        }
        this.setState({loading: true, error: null})
        request
            .then(rs => this.setState({detail: rs.data, loading: false}))
            .catch(e => this.setState({detail: null, loading: false, error: e.message || '读取容器信息失败'}))
    }

    /**
     * 容器操作：启动 / 停止 / 重启。
     * 删除走 confirmRemove（需要「强制删除」勾选，且要等待接口返回删除结果），不从这里直接调用。
     */
    action = (name, extra) => {
        const {hostId, containerId} = this.state.params
        const targetId = (this.state.detail && this.state.detail.id) || containerId
        return HttpClient.post(`admin/container/${name}`, null,
            {...extra, hostId, containerId: targetId}).then(rs => {
            message.success(rs.message || '操作成功')
            setTimeout(this.load, 600)
        })
    }

    /**
     * 启动 / 停止 / 重启按钮：操作期间展示 loading 并禁用同组按钮。
     * 错误提示由 HttpClient 统一弹出，这里只负责吞掉 Promise 以免控制台告警。
     */
    handleAction = (name) => {
        this.setState({actionLoading: name})
        this.action(name).catch(() => {
        }).finally(() => {
            this.setState({actionLoading: null})
        })
    }

    openRemoveModal = () => {
        this.setState({removeOpen: true, removeForce: false, removing: false, removeError: null})
    }

    closeRemoveModal = () => {
        this.setState({removeOpen: false, removeForce: false, removing: false, removeError: null})
    }

    /**
     * 确认删除：运行中的容器必须勾选「强制删除」，否则 Docker 会直接拒绝。
     * <p>
     * 删除是同步的：弹窗保持打开并显示「正在删除」，等后端确认容器已经删掉（docker rm 返回）
     * 后再提示结果并关闭本页签；失败时留在弹窗里显示原因，方便用户处理后重试。
     */
    confirmRemove = () => {
        const {detail, removeForce, params} = this.state
        const force = detail && isRunningState(detail.state) ? removeForce : false
        const targetId = (detail && detail.id) || params.containerId
        this.setState({removing: true, removeError: null})
        // 失败原因在弹窗里内联展示（不再额外弹全局错误提示），方便对照重试
        HttpClient.post('admin/container/remove', null,
            {hostId: params.hostId, containerId: targetId, force}, {autoShowErrorMessage: false})
            .then(rs => {
                this.setState({removing: false})
                message.success(rs.message || '容器已删除')
                PageUtils.closeCurrent()
            })
            .catch(e => this.setState({removing: false, removeError: e.message || '删除失败'}))
    }

    render() {
        const {loading, detail, error, activeKey, paneHeight,
            removeOpen, removeForce, removing, removeError, actionLoading} = this.state
        const {hostId, containerId, appId} = this.state.params

        if (!containerId && !appId) {
            return <Page padding>
                <Result status='warning' title='缺少容器信息'
                        subTitle='请从主机详情或应用详情页的容器入口打开'/>
            </Page>
        }

        if (loading) {
            return <Page padding><div className='center-box'><Spin/></div></Page>
        }
        if (error) {
            return <Page padding><Alert type='error' showIcon title={error}/></Page>
        }
        if (!detail) {
            return <Page padding><Alert type='info' showIcon title='容器不存在'/></Page>
        }

        const running = !!detail.running
        // 删除确认弹窗里的「强制删除」只在容器处于运行 / 暂停 / 重启中时要求
        const removeRunning = isRunningState(detail.state)
        // 以 inspect 结果为准：应用重新部署后 URL 里的 containerId 可能已经过期
        const targetId = detail.id || containerId
        const logUrl = appId ? `/admin/ws/log/${appId}` : wsContainerLogPath(hostId, targetId)
        const logDownloadUrl = appId
            ? `/admin/app/containerLogDownload?id=${encodeURIComponent(appId)}`
            : `/admin/container/logDownload?hostId=${encodeURIComponent(hostId)}`
                + `&containerId=${encodeURIComponent(targetId)}`
        const logsUrl = appId
            ? `/admin/app/containerLogs?id=${encodeURIComponent(appId)}`
            : `/admin/container/logs?hostId=${encodeURIComponent(hostId)}`
                + `&containerId=${encodeURIComponent(targetId)}`

        const runningDuration = running ? formatRunningDuration(detail.startedAt) : null
        const canOperate = PermUtils.hasPermission('container:operate')
        const canAppSave = !appId && PermUtils.hasPermission('app:save')

        const header = <Card size='small' className='mb-3' styles={{body: {padding: '12px 16px'}}}>
            <div style={{
                display: 'flex', alignItems: 'center', justifyContent: 'space-between',
                gap: 16, flexWrap: 'wrap',
            }}>
                <div style={{minWidth: 0}}>
                    <Space size={8} wrap>
                        <Typography.Title level={4} style={{margin: 0, wordBreak: 'break-all'}}>
                            {detail.name}
                        </Typography.Title>
                        <Tag color={stateColor(detail.state)}>{stateLabel(detail.state)}</Tag>
                        {runningDuration && <Typography.Text type='secondary'>已运行 {runningDuration}</Typography.Text>}
                        {detail.status && <Typography.Text type='secondary'>{detail.status}</Typography.Text>}
                    </Space>
                    <div style={{marginTop: 6}}>
                        <Typography.Text type='secondary' style={{fontSize: 12}}>
                            镜像 {detail.image || '-'}　·　容器 ID {detail.idShort}　·　创建于 {formatTime(detail.created)}
                        </Typography.Text>
                    </div>
                </div>
                <Space>
                    {canOperate && <>
                        <Button size='small' disabled={running || !!actionLoading}
                                loading={actionLoading === 'start'}
                                onClick={() => this.handleAction('start')}>启动</Button>
                        <Button size='small' disabled={!running || !!actionLoading}
                                loading={actionLoading === 'stop'}
                                onClick={() => this.handleAction('stop')}>停止</Button>
                        <Button size='small' disabled={!running || !!actionLoading}
                                loading={actionLoading === 'restart'}
                                onClick={() => this.handleAction('restart')}>重启</Button>
                        <Button size='small' danger disabled={!!actionLoading}
                                onClick={this.openRemoveModal}>删除</Button>
                    </>}
                    {canAppSave &&
                        <Button size='small' onClick={() => this.setState({convertOpen: true})}>转为应用</Button>}
                    <Button size='small' icon={<ReloadOutlined/>} onClick={this.load}>刷新</Button>
                </Space>
            </div>
        </Card>

        const items = [
            {
                key: 'logs',
                label: '日志',
                children: <ContainerLogs url={logUrl} downloadUrl={logDownloadUrl} logsUrl={logsUrl}
                                         height={paneHeight}/>
            },
            {
                key: 'stats',
                label: '监控',
                // 只采当前容器的 docker stats；已停止的容器没有用量，组件内部会提示
                children: <ContainerStats hostId={hostId} containerId={targetId}
                                          running={running} height={paneHeight}/>
            },
            {
                key: 'files',
                label: '文件',
                // 内容比一屏短时撑满页签区域（不留空白），长时跟随内容自然增长、由页面统一滚动，
                // 不再套一层固定高度的内滚动
                children: <div style={{minHeight: paneHeight}}>
                    {!hostId && !appId
                        ? <Alert type='warning' showIcon title='缺少主机信息，无法浏览文件'/>
                        : running
                            ? <ContainerFiles hostId={hostId} containerId={targetId}/>
                            : <Alert type='warning' showIcon title='容器未运行，无法浏览文件'/>}
                </div>
            },
            {
                key: 'console',
                label: '终端',
                children: !hostId && !appId
                    ? <Alert type='warning' showIcon title='缺少主机信息，无法打开终端'/>
                    : <ContainerConsole hostId={hostId} containerId={targetId} running={running}
                                            height={paneHeight}/>,
            },
            {
                key: 'info',
                label: '详情',
                // 长路径 / 长 ID 强制换行，避免表格撑宽内容区出现横向滚动条；
                // 内容比一屏短时撑满页签区域，长时由页面统一滚动，不再套一层内滚动
                children: <div className='container-detail-pane' style={{minHeight: paneHeight}}>
                    <ContainerInfo detail={detail}/>
                    <ContainerConfig detail={detail}/>
                </div>
            },
        ]

        return <Page padding>
            {header}
            <Card size='small' ref={this.cardRef} styles={{body: {padding: 12}}}>
                <Tabs destroyOnHidden activeKey={activeKey} items={items}
                      onChange={key => this.setState({activeKey: key})}/>
            </Card>

            {/* 删除确认：运行中的容器必须显式勾选「强制删除」，否则 Docker 会拒绝普通删除。
                删除期间弹窗不可关闭（关闭后请求仍在跑，容易让人以为已经取消），
                等接口返回后提示结果：成功关闭页签，失败留下原因方便重试。 */}
            <Modal title='删除容器'
                   open={removeOpen}
                   okText={removing ? '删除中…' : '删除'}
                   cancelText='取消'
                   okButtonProps={{danger: true, loading: removing, disabled: removeRunning && !removeForce}}
                   cancelButtonProps={{disabled: removing}}
                   closable={!removing}
                   keyboard={!removing}
                   maskClosable={false}
                   onOk={this.confirmRemove}
                   onCancel={this.closeRemoveModal}
                   destroyOnHidden
                   width={520}>
                <div>
                    确定删除容器 <Typography.Text strong>{detail.name}</Typography.Text>？删除后不可恢复。
                </div>
                {removeRunning && <>
                    <Alert className='mt-3' type='warning' showIcon
                           title='容器正在运行，普通删除会被 Docker 拒绝'
                           description='勾选下方「强制删除」后平台会先停止（kill）容器再删除；也可以先在「详情」页签点「停止」，等状态变成已退出后再删除。'/>
                    <Checkbox className='mt-3' checked={removeForce} disabled={removing}
                              onChange={e => this.setState({removeForce: e.target.checked})}>
                        强制删除（停止并删除运行中的容器）
                    </Checkbox>
                </>}
                {removing &&
                    <div className='mt-3' style={{display: 'flex', alignItems: 'center', gap: 8}}>
                        <Spin size='small'/>
                        <Typography.Text type='secondary'>
                            正在删除容器，删除完成前请勿关闭页面…
                        </Typography.Text>
                    </div>}
                {removeError && !removing &&
                    <Alert className='mt-3' type='error' showIcon title='删除失败' description={removeError}/>}
            </Modal>

            <ConvertToAppModal open={this.state.convertOpen}
                               hostId={hostId}
                               containerId={targetId}
                               onCancel={() => this.setState({convertOpen: false})}/>
        </Page>
    }
}
