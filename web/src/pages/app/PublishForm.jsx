import React from "react";
import {AutoComplete, Button, Divider, Form, Input, message, Modal, Skeleton, Switch, Typography} from "antd";
import {FieldRemoteSelect, HttpClient, PageUtils, Perm, PermUtils} from "@jiangood/open-admin";

/**
 * 部署标签页
 */
export default class extends React.Component {

    state = {
        app: {},
        appLoading: true,

        tagOptions: [],
        versionOptions: [],
        configVersions: [],
    }

    componentDidMount() {
        this.id = this.props.appId

        this.setState({appLoading: true})
        this.reloadApp().finally(() => {
            this.setState({appLoading: false})
        })

        HttpClient.get('admin/app/versions', {id: this.id}).then(rs => {
            this.setState({versionOptions: rs.data || []})
        })
        HttpClient.get('admin/app/configVersions', {id: this.id}).then(rs => {
            this.setState({configVersions: rs.data || []})
        })
    }

    /** 重新读取应用信息 */
    reloadApp = () => {
        return HttpClient.get('admin/app/get', {id: this.id}).then(rs => {
            this.setState({app: rs.data})
        })
    }

    rollbackConfig = (versionId) => {
        HttpClient.get('admin/app/rollbackConfig', {id: this.id, versionId}).then(rs => {
            message.success(rs.message || '已提交回滚部署')
            this.props.onChange({redeploy: true, tabs: ['containerConfig']})
        })
    }

    setAutoDeploy = (autoDeploy) => {
        // 自动发布开关不影响容器，不通知父级刷新；保持开关自身状态即可
        HttpClient.get("admin/app/autoDeploy", {id: this.id, autoDeploy}).then(() => {
            this.setState(s => ({app: {...s.app, autoDeploy}}))
        })
    }

    updateVersion = (values) => {
        HttpClient.get("admin/app/updateVersion", {id: this.id, version: values.version}).then(rs => {
            message.success(rs.message || '部署已开始')
            // 版本变化会影响容器配置元数据（镜像声明的端口 / 卷），一并刷新
            this.props.onChange({redeploy: true, tabs: ['containerConfig']})
        })
    }
    copyApp = (values) => {
        const hide = message.loading('复制中..', 0)
        HttpClient.post("admin/app/copyApp", {
            appId: this.id,
            hostId: values.hostId,
            name: values.name
        }).then(rs => {
            const newAppId = rs.data.id;
            message.success(rs.message || '复制完成')
            Modal.confirm({
                icon: null,
                title: '复制完成',
                content: '是否打开新的应用？',
                onOk() {
                    PageUtils.open('/app/view?id=' + newAppId)
                }
            })
        }).finally(hide)
    }

    migrateApp = (values) => {
        const hide = message.loading('迁移中..', 0)
        HttpClient.post('admin/app/migrateApp', {
            appId: this.id,
            hostId: values.hostId
        }).then(rs => {
            message.success(rs.message || '迁移已开始')
            // 应用记录仍在，仅主机变化：重新部署后，容器配置（绑定路径）要跟着刷新
            this.props.onChange({redeploy: true, tabs: ['containerConfig']})
        }).finally(hide)
    }

    /**
     * 名称是否已被其他应用占用（配合后端 admin/app/existsName）。
     */
    checkNameUnique = (value) => {
        // 第二个回调只处理“接口请求失败”，放行交给提交时后端校验兜底；
        // 命中重名时在上面 reject，不会被这里吞掉。
        return HttpClient.get('admin/app/existsName', {name: value}).then(rs => {
            if (rs.data) {
                return Promise.reject(new Error('应用名称已存在'))
            }
            return Promise.resolve()
        }, () => Promise.resolve())
    }

    validateCopyName = (_, value) => {
        return value ? this.checkNameUnique(value) : Promise.resolve()
    }


    render() {
        const {app, appLoading} = this.state;

        if (appLoading) {
            return <Skeleton active={true}/>
        }

        const canDeploy = PermUtils.hasPermission('app:deploy')
        const rowStyle = {
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            gap: 16,
            flexWrap: 'wrap',
        }

        return <>

            <div style={rowStyle}>
                <div style={{flex: '1 1 260px'}}>
                    <div>构建后自动部署</div>
                    <Typography.Text type='secondary'>本项目镜像构建成功后，立即更新应用</Typography.Text>
                </div>
                <Form onValuesChange={changedValues => this.setAutoDeploy(changedValues.autoDeploy)}>
                    <Form.Item
                        name='autoDeploy'
                        valuePropName="checked"
                        style={{marginBottom: 0}}
                        initialValue={app.autoDeploy}>
                        <Switch disabled={!canDeploy}/>
                    </Form.Item>
                </Form>
            </div>

            <Divider className='mt-3 mb-3'/>

            <div style={rowStyle}>
                <div>
                    <div>手动发布</div>
                    <Typography.Text type='secondary'>选择版本后更新应用</Typography.Text>
                </div>
                <Form onFinish={this.updateVersion} layout={'inline'}>
                    <Form.Item name='version' style={{marginBottom: 0}}
                               rules={[{required: true, message: '请选择或输入版本'}]}>
                        <AutoComplete style={{width: 180}}
                                      options={this.state.versionOptions}
                                      filterOption={(inputValue, option) =>
                                          (option?.value ?? '').toUpperCase().indexOf(inputValue.toUpperCase()) !== -1
                                      }
                                      placeholder='请选择或输入版本号'/>
                    </Form.Item>
                    <Button type="primary" htmlType='submit'>更新应用</Button>
                </Form>
            </div>

            <Divider className='mt-3 mb-3'/>

            <div>
                <div>配置版本</div>
                <Typography.Text type='secondary'>每次成功部署自动保存配置快照，可回滚到历史版本</Typography.Text>
                <div style={{marginTop: 12}}>
                    {this.state.configVersions.length === 0 && (
                        <Typography.Text type='secondary'>暂无配置版本记录</Typography.Text>
                    )}
                    {this.state.configVersions.map(v => (
                        <div key={v.id} style={{...rowStyle, padding: '6px 0'}}>
                            <span>
                                v{v.versionNo} · {v.imageTag || '-'} · {v.triggerType || '-'}
                                {v.createTime ? ' · ' + v.createTime : ''}
                            </span>
                            <Button size='small' disabled={!canDeploy}
                                    onClick={() => this.rollbackConfig(v.id)}>回滚到此版本</Button>
                        </div>
                    ))}
                </div>
            </div>

            <Divider className='mt-3 mb-3'/>

            <div style={rowStyle}>
                <div>
                    <div>复制应用</div>
                    <Typography.Text type='secondary'>复制应用不会自动部署，也不会复制主机上的文件</Typography.Text>
                </div>
                <Form onFinish={this.copyApp} layout='inline'>
                    <Form.Item name='name' style={{marginBottom: 0}} validateTrigger='onBlur'
                               rules={[
                                   {required: true, message: '请输入应用名称'},
                                   {pattern: /^[A-Za-z]/, message: '必须以字母开头'},
                                   {validator: this.validateCopyName},
                               ]}>
                        <Input style={{width: 200}} placeholder='请输入新应用名称'/>
                    </Form.Item>

                    <Form.Item name='hostId' style={{marginBottom: 0}} rules={[{required: true}]}>
                        <FieldRemoteSelect url='admin/host/options' placeholder='请选择新主机' style={{width: 300}}/>
                    </Form.Item>

                    <Button type="primary" htmlType='submit'>确定复制</Button>
                </Form>
            </div>

            <Divider className='mt-3 mb-3'/>

            <div style={rowStyle}>
                <div>
                    <div>迁移应用</div>
                    <Typography.Text type='secondary'>在原主机停止并移除容器，切换到目标主机后重新部署</Typography.Text>
                </div>
                <Form onFinish={this.migrateApp} layout='inline'>
                    <Form.Item name='hostId' style={{marginBottom: 0}} rules={[{required: true}]}>
                        <FieldRemoteSelect url='admin/host/options' placeholder='请选择目标主机' style={{width: 300}}/>
                    </Form.Item>

                    <Perm code='app:migrate'>
                        <Button danger type="primary" htmlType='submit'>迁移应用</Button>
                    </Perm>
                </Form>
            </div>

        </>
    }
}
