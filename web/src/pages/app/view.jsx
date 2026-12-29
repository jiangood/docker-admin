import {
    Alert,
    AutoComplete,
    Button,
    Card,
    Checkbox,
    Col,
    Descriptions,
    Divider,
    Form,
    Input,
    message,
    Modal,
    Popover,
    Row,
    Space,
    Spin,
    Tabs,
    Tag,
    Tooltip,
    Typography
} from 'antd';
import React from 'react';
import {ReloadOutlined} from "@ant-design/icons";
import ConfigForm from "./ConfigForm";
import {history} from "@jiangood/open-admin";

import {HttpClient, Page, PageUtils} from "@jiangood/open-admin";
import PublishForm from "./PublishForm";
import ContainerLogs from "../../components/container/ContainerLogs";
import {FillSpace} from "@jiangood/open-admin";
import DeployLogList from "./DeployLogList";
import LinkButton from "../../components/LinkButton";
import {stateColor, stateLabel} from "../../components/container/utils";

const Item = Descriptions.Item

export const pageMeta = {
    title: '应用详情',
}

/**
 * 等待「部署中」状态出现的最长时间（毫秒）。部署下发是异步的，@Async 任务登记 deploying 有延迟；
 * 触发部署后按 1s 轮询，观察到 deploying 后持续轮询直到它结束，始终没观察到则到此超时收尾。
 */
const DEPLOY_PROBE_TIMEOUT = 10000

/** 详情页各标签的 key；刷新令牌按此逐项递增（「设置」直接读 app 状态，不需要令牌） */
const TAB_KEYS = ['containerLog', 'containerConfig', 'deploy', 'deployLog']

export default class extends React.Component {

    state = {
        loading: true,
        app: {},

        containerLoading: true,
        container: {},


        tagOptions: [],


        showEditName: false,
        newName: '',

        deployVisible: false,
        versionOptions: [],

        activeTab: 'containerLog',

        stopping: false,
        starting: false,

        deleting: false,

        deployLoading: false,
        deploySubmitting: false,

        // 各标签的刷新令牌：对应值 +1 只让该标签重挂载并重新拉取数据，其他标签不受影响
        tabTokens: {containerLog: 0, containerConfig: 0, deploy: 0, deployLog: 0},
    }

    deployFormRef = React.createRef()

    /** onShow 首次调用与 componentDidMount 重叠，跳过第一次，只在从容器详情页切回来时刷新 */
    shownOnce = false

    componentDidMount() {
        let id = PageUtils.currentParams().id
        this.id = id;
        this._mounted = true;
        this.loadApp();
        this.loadContainer();
    }

    componentWillUnmount() {
        this._mounted = false;
        clearTimeout(this.pollTimer)
    }

    /** 从容器详情页切回来时刷新容器状态：停止 / 删除 / 重启都在那边完成 */
    onShow() {
        if (!this.shownOnce) {
            this.shownOnce = true
            return
        }
        this.loadContainer()
    }


    loadApp = () => {
        return HttpClient.get('app/get', {id: this.id}).then(rs => {
            this.setState({app: rs.data, loading: false});
        })
    }

    /** 跳转镜像详情：应用只存 imageUrl，需先按地址查到镜像 id */
    openImage = () => {
        const {app} = this.state
        if (!app.imageUrl) {
            return
        }
        HttpClient.get('image/getByUrl', {imageUrl: app.imageUrl}, {toastError: false})
            .then(rs => {
                if (!rs.data?.id) {
                    // 应用只存 imageUrl，镜像列表里不一定有对应记录（外部镜像 / 未收录 / 已删除），
                    // 说“镜像不存在”会让人误以为镜像（镜像仓库或主机上）真的没了
                    message.warning('平台未收录该镜像')
                    return
                }
                PageUtils.open('/image/view?id=' + rs.data.id)
            })
            .catch(e => {
                message.warning(e.message || '无法打开镜像详情，请确认是否有镜像查看权限')
            })
    }

    /**
     * 拉取容器状态。
     * @param silent 静默轮询：不显示「检测中…」，避免部署轮询期间顶部状态每秒闪烁
     */
    loadContainer = (silent = false) => {
        if (!this._mounted) {
            return
        }
        if (!silent) {
            this.setState({containerLoading: true})
        }
        return HttpClient.get("app/container", {id: this.id}).then(rs => {
            if (!this._mounted) {
                return
            }
            const container = rs.data;
            this.setState({container})

            const deploying = container.state === 'deploying'

            // 默认仅在「部署中」时继续轮询
            let keepPolling = deploying
            const watch = this.deployWatch
            if (watch) {
                if (deploying) {
                    watch.seenDeploying = true
                } else if (watch.seenDeploying) {
                    // 部署已结束：刷新部署日志与容器标签，展示最终状态
                    this.deployWatch = null
                    this.bumpTokens(['deployLog', 'containerLog'])
                    keepPolling = false
                } else if (Date.now() - watch.startedAt > DEPLOY_PROBE_TIMEOUT) {
                    // 兜底：始终没观察到 deploying（部署极快已结束，或已失败），不再空转轮询
                    this.deployWatch = null
                    this.bumpTokens(['deployLog', 'containerLog'])
                    keepPolling = false
                } else {
                    // @Async 任务登记 deploying 有延迟，继续探
                    keepPolling = true
                }
            }

            clearTimeout(this.pollTimer)
            if (keepPolling) {
                this.pollTimer = setTimeout(() => this.loadContainer(true), 1000)
            }
        }).catch(() => {
        }).finally(() => {
            if (this._mounted && !silent) {
                this.setState({containerLoading: false})
            }
        })
    }

    reload = () => {
        return Promise.all([this.loadApp(), this.loadContainer()])
    };

    /**
     * 只让指定标签重挂载并重新拉取数据，其余标签保持原样（不再整块骨架屏遮挡）。
     */
    bumpTokens = (keys) => {
        this.setState(s => {
            const tabTokens = {...s.tabTokens}
            keys.forEach(k => tabTokens[k] = (tabTokens[k] || 0) + 1)
            return {tabTokens}
        })
    }

    /**
     * 子标签通知「配置已修改」。只有真正影响容器 / 部署的操作才需要刷新。
     * @param redeploy 是否触发了重新部署；true 时进入部署观察，部署结束后再刷新日志与容器标签
     * @param tabs     需要立即重挂载的标签 key；不传则不动任何标签
     */
    handleChanged = ({redeploy = false, tabs, refreshApp = false} = {}) => {
        if (refreshApp) {
            this.loadApp().catch(() => {
            })
        }
        if (redeploy) {
            this.deployWatch = {seenDeploying: false, startedAt: Date.now()}
            this.reload().catch(() => {
            })
        }
        if (tabs && tabs.length > 0) {
            this.bumpTokens(tabs)
        }
    }

    /** 手动刷新：重拉顶部信息并让所有标签重新拉取（不遮挡内容） */
    manualRefresh = () => {
        this.reload().catch(() => {
        })
        this.bumpTokens(TAB_KEYS)
    }

    /**
     * 直连访问地址：桥接模式下把 TCP 端口映射到主机侧的「主机 IP + 主机端口」拼成 http 地址，
     * 点击在新窗口打开（UDP 端口与未映射主机端口的项没有 http 地址，直接跳过）。
     * 主机未填 IP 时返回空数组（不展示，避免拼出无意义的地址）。
     */
    accessUrls = () => {
        const {app} = this.state
        const ip = (app.host?.ip || '').trim()
        const config = app.config || {}
        const networkMode = (config.networkMode || 'bridge').toLowerCase()
        if (!ip || networkMode !== 'bridge') {
            return []
        }
        return (config.ports || []).flatMap(p => {
            if (!p || p.publicPort == null || String(p.protocol || 'tcp').toLowerCase() !== 'tcp') {
                return []
            }
            const m = String(p.publicPort).trim().match(/^(\d+)(?:\s*[-~～]\s*(\d+))?$/)
            if (!m) {
                return []
            }
            const start = parseInt(m[1], 10)
            const end = m[2] !== undefined ? parseInt(m[2], 10) : start
            if (isNaN(start) || isNaN(end) || end < start) {
                return []
            }
            const urls = []
            for (let port = start; port <= end; port++) {
                urls.push('http://' + ip + ':' + port)
            }
            return urls
        })
    }

    /** 打开容器详情页（应用维度），默认打开日志页签。
     *  附带 hostId：文件 / 终端页签走主机维度接口（api/container/*），缺少 hostId 会报「hostId 不能为空」。 */
    openContainer = () => {
        const hostId = this.state.app.host?.id
        PageUtils.open(`/container/view?appId=${encodeURIComponent(this.state.app.id)}`
            + (hostId ? `&hostId=${encodeURIComponent(hostId)}` : ''))
    }

    openDeploy = () => {
        this.setState({deployLoading: true})
        HttpClient.get('app/versions', {id: this.state.app.id}).then(rs => {
            this.setState({
                versionOptions: rs.data || [],
                deployVisible: true
            })
        }).finally(() => {
            this.setState({deployLoading: false})
        })
    }

    submitDeploy = () => {
        this.deployFormRef.current.validateFields().then(values => {
            this.setState({deploySubmitting: true})

            const hide = message.loading('部署中…', 0)
            HttpClient.get('app/updateVersion', {
                id: this.state.app.id,
                version: values.version,
                forcePull: values.forcePull
            }).then(rs => {
                message.success(rs.message || '部署已开始')
                this.setState({deployVisible: false, activeTab: 'deployLog'})
                this.handleChanged({redeploy: true})
            }).finally(() => {
                hide()
                this.setState({deploySubmitting: false})
            })
        })
    }
    start = () => {
        this.setState({starting: true})
        HttpClient.post('app/start/' + this.state.app.id).then(rs => {
            message.success(rs.message || '启动成功')
            this.reload().catch(() => {
            })
            this.bumpTokens(['containerLog'])
        }).finally(() => {
            this.setState({starting: false})
        })
    }
    stop = () => {
        this.setState({stopping: true})
        HttpClient.post('app/stop/' + this.state.app.id).then(rs => {
            message.success(rs.message || '已停止')
            this.reload().catch(() => {
            })
            this.bumpTokens(['containerLog'])
        }).finally(() => {
            this.setState({stopping: false})
        })
    }

    handleDelete = () => {
        const id = this.state.app.id
        this.setState({deleting: true})
        HttpClient.get("app/delete", {id}).then(rs => {
            message.success(rs.message || '删除成功')
            history.push('/app')
        }).catch(() => {
            this.setState({deleting: false})
            Modal.confirm({
                title: '删除失败',
                content: '是否强制删除数据',
                okText: '强制删除数据',
                cancelText: '取消',
                onOk: () => {
                    this.setState({deleting: true})
                    return HttpClient.get("app/delete", {id, force: true}).then(rs => {
                        message.success(rs.message || '删除成功')
                        history.push('/app')
                    }).catch(() => {
                        this.setState({deleting: false})
                    })
                }
            })

        })
    }

    rename = () => {
        let appId = this.state.app.id;
        let {newName} = this.state;
        const hide = message.loading('指令发送中…')
        HttpClient.post("app/rename", {appId, newName}).then(rs => {
            message.success(rs.message || '名称已修改')
            this.setState({app: rs.data, showEditName: false})
        }).finally(hide)
    }

    render() {
        const {container, app, loading, containerLoading, stopping, starting, deployLoading, deploySubmitting} = this.state;

        if (loading) {
            return <Page padding><Spin/></Page>
        }
        const {state} = container;
        const accessUrls = this.accessUrls()


        return (<Page padding>
            
            <Card title={app.name} extra={<Space>
                <Button disabled={state !== 'exited'} loading={starting} onClick={this.start}>启动</Button>
                <Button disabled={state !== 'running'} loading={stopping} onClick={this.stop}>停止</Button>
                <Button onClick={this.openDeploy} loading={state === 'deploying' || deployLoading} type="primary">重新部署</Button>
                <Button disabled={!container.id} onClick={this.openContainer}>容器详情</Button>
            </Space>}>


                <Descriptions size="small">
                    <Item label='镜像' span={2}>
                        <Typography.Link onClick={this.openImage}>{app.imageUrl}:{app.imageTag}</Typography.Link>
                    </Item>

                    <Item label='状态'>
                        {containerLoading ? '检测中…' :
                            <Tag color={stateColor(state)}>
                                {container.status || stateLabel(state)}</Tag>}

                    </Item>

                    <Item label='主机'>
                        {app.host?.name}{app.host?.ip ? '（' + app.host.ip + '）' : ''}
                    </Item>

                    <Item label='访问地址'>
                        {accessUrls.length === 0 ? '-' : <Space orientation='vertical' size={2}>
                            {accessUrls.slice(0, 1).map(url => (
                                <a key={url} href={url} target='_blank' rel='noreferrer'>{url}</a>
                            ))}
                            {accessUrls.length > 1 && (
                                <Popover trigger='click' placement='bottomLeft' title={`全部访问地址（${accessUrls.length} 个）`}
                                         content={<Space orientation='vertical' size={2}
                                                         style={{maxHeight: 320, overflowY: 'auto'}}>
                                             {accessUrls.map(url => (
                                                 <a key={url} href={url} target='_blank' rel='noreferrer'>{url}</a>
                                             ))}
                                         </Space>}>
                                    <Typography.Link>展开全部（共 {accessUrls.length} 个）</Typography.Link>
                                </Popover>
                            )}
                        </Space>}
                    </Item>

                    <Item label='组织机构'>  {app.sysOrg?.name} </Item>

                    <Item label='备注'>  {app.remark} </Item>

                </Descriptions>


            </Card>


            <Card className='mt-4'>
                {this.renderTabs()}
            </Card>

            <Modal title='重新部署'
                   open={this.state.deployVisible}
                   onOk={this.submitDeploy}
                   confirmLoading={deploySubmitting}
                   onCancel={() => this.setState({deployVisible: false})}
                   destroyOnHidden>
                <Form ref={this.deployFormRef} layout='vertical'
                      initialValues={{version: app.imageTag, forcePull: false}}>
                    <Form.Item name='version' label='版本'
                               rules={[{required: true, message: '请选择或输入版本'}]}>
                        <AutoComplete options={this.state.versionOptions}
                                      filterOption={(inputValue, option) =>
                                          (option?.value ?? '').toUpperCase().indexOf(inputValue.toUpperCase()) !== -1
                                      }
                                      placeholder='请选择或输入版本号'/>
                    </Form.Item>
                    <Form.Item name='forcePull' valuePropName='checked' style={{marginBottom: 0}}>
                        <Checkbox>强制拉取镜像</Checkbox>
                    </Form.Item>
                </Form>
            </Modal>

        </Page>)
    }

    renderTabs = () => {
        const {app, container, tabTokens} = this.state


        const items = [
            {
                key: 'deployLog',
                label: '部署日志',
                children: <DeployLogList key={'deployLog-' + tabTokens.deployLog} appId={app.id}
                                         deploying={container?.state === 'deploying'}/>
            },
            {
                key: 'containerLog',
                label: '容器日志',
                children: container && container.id
                    ? <FillSpace>
                        {({height}) => <ContainerLogs key={'containerLog-' + tabTokens.containerLog}
                                                      url={`/api/ws/log/${app.id}`}
                                                      downloadUrl={`/api/app/containerLogDownload?id=${encodeURIComponent(app.id)}`}
                                                      logsUrl={`/api/app/containerLogs?id=${encodeURIComponent(app.id)}`}
                                                      height={height}/>}
                    </FillSpace>
                    : <Alert type='info' showIcon title='容器未部署'/>
            },
            {
                key: 'containerConfig',
                label: '参数配置',
                children: <ConfigForm key={'containerConfig-' + tabTokens.containerConfig} app={app}
                                      onChange={this.handleChanged}/>
            },

            {
                key: 'deploy',
                label: '部署',
                children: <PublishForm key={'deploy-' + tabTokens.deploy} appId={app.id}
                                       onChange={this.handleChanged}/>
            },
            {
                key: 'setting',
                label: "设置",
                children: <>
                    <Row wrap={false}>
                        <Col flex="100px">名称</Col>
                        <Col flex="auto">

                            {!this.state.showEditName ? <div>
                                {this.state.app.name} <LinkButton onClick={() => this.setState({
                                newName: this.state.app.name,
                                showEditName: true
                            })}>修改名称</LinkButton>
                            </div> : <div>

                                <Input value={this.state.newName} style={{width: 200}}
                                       onChange={e => this.setState({newName: e.target.value})}></Input>
                                <Button type={"primary"} onClick={this.rename}>确定</Button>
                            </div>}

                        </Col>

                    </Row>


                    <Divider></Divider>
                    <Row wrap={false}>
                        <Col flex="100px">删除应用</Col>
                        <Col flex="auto">
                            <Space orientation={"vertical"}>
                                <Alert
                                    title="请注意，删除应用将清除该应用的所有数据，且该操作不能被恢复，您确定要删除吗?"
                                    type="warning"
                                ></Alert>
                                <Button danger type="primary" loading={this.state.deleting}
                                        onClick={this.handleDelete}>删除应用</Button>
                            </Space>
                        </Col>
                    </Row>
                </>
            }
        ]


        return <Tabs items={items} activeKey={this.state.activeTab}
                     onChange={activeTab => this.setState({activeTab})}
                     tabBarExtraContent={{
                         right: <Tooltip title='刷新'>
                             <Button type='text' size='small' icon={<ReloadOutlined/>}
                                     onClick={this.manualRefresh}/>
                         </Tooltip>
                     }}></Tabs>
    }

}



